/**
 * The sections of the Mail control tab, in display order — the tab's one
 * extension point (email plan v3 §11).
 *
 * How to add a section (held mail, the mail log, S/MIME and the sending-health
 * check, reply review, the thread audience arrive this way with their branches):
 *
 * 1. Write a component `({ ctx }: { ctx: MailControlContext }) => …` that reads
 *    its own REST endpoint (a hook in `hooks/use-channels.ts`) and, if it
 *    changes anything, writes through that endpoint with the version it read
 *    (`expectedVersion`; on 409 reload and say so). Offer controls only when
 *    `ctx.access.canEdit`, apply nothing while `ctx.disabled`, and call
 *    `ctx.onChanged(newVersion)` after a stored change. A section without a
 *    targeted endpoint saves the stored document through
 *    `useIntegrationSectionSave`.
 * 2. Append an entry below: `rest` names its endpoints, `mcp` the MCP tools
 *    that read and change the same thing — every control the section offers
 *    must have one (add the tool to the backend, `EscalationGuard` and the
 *    tool counts if it does not exist). `visible` limits who sees it.
 * 3. Add the section to the parity table in `docs/email-integration.md`, its
 *    strings to all 11 locales, and a test in `__tests__/mail-control-tab.test.tsx`.
 */
import { Clock, FileText, Mail, Send, ShieldCheck, UserCog, Users } from "lucide-react";
import { EmailSenderRolesEditor } from "@/components/channels/email-sender-roles";
import { EmailSendOutEditor } from "@/components/channels/email-send-out";
import { SenderListsSection } from "./sender-lists-section";
import { ApprovalPolicySection } from "./approval-policy-section";
import { GateSettingsSection } from "./gate-settings-section";
import { WaitingSection } from "./waiting-section";
import { PolicySummarySection } from "./policy-summary-section";
import type { MailControlSection } from "./types";

export const MAIL_CONTROL_SECTIONS: readonly MailControlSection[] = [
  {
    id: "policy",
    title: ["mailControl.policy.title", "Policy summary"],
    description: ["mailControl.policy.description", "Who can do what by mail, in plain words — derived from the stored configuration."],
    icon: FileText,
    rest: { read: "GET /channelstore/channels/{id}/email-policy" },
    mcp: { read: ["read_email_policy"] },
    Component: PolicySummarySection,
  },
  {
    id: "senders",
    title: ["mailControl.senders.title", "Sender lists"],
    description: ["mailControl.senders.description", "Who may make the agent run at all. Each change is a new version, audited with its reason."],
    icon: Users,
    rest: { read: "GET /channelstore/channels/{id}/email-senders", write: "POST /channelstore/channels/{id}/email-senders" },
    mcp: { read: ["list_email_senders"], write: ["update_email_senders"] },
    Component: ({ ctx }) => (
      <SenderListsSection ctx={ctx} />
    ),
  },
  {
    id: "roles",
    title: ["mailControl.roles.title", "Sender roles"],
    description: ["mailControl.roles.description", "It matters who said it: what each authenticated sender's role may reach."],
    icon: UserCog,
    rest: { read: "GET /channelstore/channels/{id}/email-roles", write: "PUT /channelstore/channels/{id}/email-roles" },
    mcp: { read: ["list_email_roles"], write: ["update_email_roles"] },
    Component: ({ ctx }) => (
      <EmailSenderRolesEditor integrationId={ctx.integrationId} canEdit={ctx.access.canEdit} disabled={ctx.disabled} versionLoading={ctx.versionLoading} onChanged={ctx.onChanged} onDirtyChange={ctx.onDirtyChange} />
    ),
  },
  {
    id: "approval",
    title: ["mailControl.approval.title", "Approval before acting"],
    description: ["mailControl.approval.description", "Per agent target: which mail turns wait for a person before the agent acts."],
    icon: ShieldCheck,
    rest: { read: "GET /channelstore/channels/{id}", write: "PUT /channelstore/channels/{id}" },
    mcp: { read: ["read_channel_integration"], write: ["update_channel_integration"] },
    Component: ApprovalPolicySection,
  },
  {
    id: "sendOut",
    title: ["mailControl.sendOut.title", "Send-out to third parties"],
    description: ["mailControl.sendOut.description", "The only addresses a send-out agent may mail, and how each send is approved."],
    icon: Send,
    rest: { read: "GET /channelstore/channels/{id}/email-send-out", write: "PUT /channelstore/channels/{id}/email-send-out" },
    mcp: { read: ["list_email_send_out"], write: ["update_email_send_out"] },
    Component: ({ ctx }) => (
      <EmailSendOutEditor integrationId={ctx.integrationId} canEdit={ctx.access.canEdit} disabled={ctx.disabled} versionLoading={ctx.versionLoading} onChanged={ctx.onChanged} onDirtyChange={ctx.onDirtyChange} />
    ),
  },
  {
    id: "gate",
    title: ["mailControl.gate.title", "Gate settings"],
    description: ["mailControl.gate.description", "Sender authentication, the per-sender and cost caps, and the reply brake."],
    icon: Mail,
    rest: { read: "GET /channelstore/channels/{id}", write: "PUT /channelstore/channels/{id}" },
    mcp: { read: ["read_channel_integration"], write: ["update_channel_integration"] },
    Component: GateSettingsSection,
  },
  {
    id: "waiting",
    title: ["mailControl.waiting.title", "Waiting for a human"],
    description: ["mailControl.waiting.description", "Paused mail turns and send-outs of this integration."],
    icon: Clock,
    rest: { read: "GET /agents/pending-approvals" },
    mcp: { read: ["list_pending_approvals"], write: ["resume_conversation"] },
    visible: (ctx) => ctx.access.isApprover,
    Component: WaitingSection,
  },
];
