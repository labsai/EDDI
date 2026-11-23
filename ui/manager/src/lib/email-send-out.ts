import type { EmailSendOutSettings } from "@/lib/api/channels";

/** One entry per line or comma; blanks dropped. */
export function splitEntries(text: string): string[] {
  return text
    .split(/[\n,]/)
    .map((entry) => entry.trim())
    .filter((entry) => entry.length > 0);
}

export interface SendOutDraft {
  enabled: boolean;
  recipients: string;
  domains: string;
  approveInternal: "every" | "new" | "never";
  maxPerDay: string;
  copyRequester: boolean;
  allowReplies: boolean;
  replyWindow: string;
}

export function draftOf(sendOut: EmailSendOutSettings | null, domains: string[]): SendOutDraft {
  return {
    enabled: sendOut?.enabled ?? false,
    recipients: (sendOut?.outboundRecipients ?? []).join("\n"),
    domains: domains.join("\n"),
    approveInternal: sendOut?.approveInternal ?? "new",
    maxPerDay: sendOut?.maxPerDay !== undefined && sendOut?.maxPerDay !== null ? String(sendOut.maxPerDay) : "",
    copyRequester: sendOut?.copyRequester ?? true,
    allowReplies: sendOut?.allowReplies ?? true,
    replyWindow: sendOut?.replyWindow ?? "",
  };
}

/** The settings a draft saves: absent fields keep the backend's defaults. */
export function settingsOf(draft: SendOutDraft): EmailSendOutSettings {
  const settings: EmailSendOutSettings = {
    enabled: draft.enabled,
    outboundRecipients: splitEntries(draft.recipients),
    approveExternal: "every",
    approveInternal: draft.approveInternal,
    copyRequester: draft.copyRequester,
    allowReplies: draft.allowReplies,
  };
  const max = Number.parseInt(draft.maxPerDay, 10);
  if (Number.isFinite(max)) settings.maxPerDay = max;
  if (draft.replyWindow.trim()) settings.replyWindow = draft.replyWindow.trim();
  return settings;
}
