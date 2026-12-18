import { useEffect, useId, useState } from "react";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";
import { Button } from "@eddi/ui";
import { Input } from "@eddi/app-kit/components/ui/input";
import { EMAIL_DEFAULTS, EMAIL_THREAD_PARTICIPANTS, emailConfigProblems, emailMode } from "@/lib/email-channel";
import { emailProblemMessage } from "@/lib/email-channel-messages";
import { rebaseRecord } from "@/lib/rebase-draft";
import { useIntegrationSectionSave } from "./use-integration-section-save";
import type { MailControlContext } from "./types";

/**
 * The platformConfig keys the gate settings section owns: who gets through and
 * how much they may cost. The conversation-only ones are offered in that mode only.
 */
const GATE_KEYS = [
  "requireAuthentication",
  "maxTurnsPerSenderPerDay",
  "dailyCostBudgetUsd",
  "ownerNotifyAddresses",
  "threadParticipants",
  "maxRepliesPerThreadPerHour",
] as const;
type GateKey = (typeof GATE_KEYS)[number];
type GateValues = Partial<Record<GateKey, string>>;

function gateValuesOf(pc: Record<string, string>): GateValues {
  const values: GateValues = {};
  for (const key of GATE_KEYS) if (pc[key] !== undefined) values[key] = pc[key];
  return values;
}

/** What the backend makes of a key's value: blank is its default. */
const GATE_DEFAULTS: Partial<Record<GateKey, string>> = {
  requireAuthentication: EMAIL_DEFAULTS.requireAuthentication,
  maxTurnsPerSenderPerDay: EMAIL_DEFAULTS.maxTurnsPerSenderPerDay,
  threadParticipants: EMAIL_DEFAULTS.threadParticipants,
  maxRepliesPerThreadPerHour: EMAIL_DEFAULTS.maxRepliesPerThreadPerHour,
};
function effective(values: GateValues, key: GateKey): string {
  const value = values[key]?.trim() || GATE_DEFAULTS[key] || "";
  // The backend reads these two case-insensitively and trims them, so " FALSE " is off and
  // "ANYAUTHENTICATEDREPLYRECIPIENT" is the mode the selector offers.
  if (key === "requireAuthentication") return value.toLowerCase();
  if (key === "threadParticipants") return EMAIL_THREAD_PARTICIPANTS.find((m) => m.toLowerCase() === value.toLowerCase()) ?? value;
  return value;
}

interface Edit {
  draft: GateValues;
  /** The stored values the edit was made against. */
  base: GateValues;
}

/**
 * The gate settings of a saved email integration: sender authentication, the
 * per-sender and cost caps, who hears about a stop, and (conversation mode)
 * who may continue a thread and the reply brake. Applied on their own, with the
 * other platformConfig keys exactly as stored.
 */
export function GateSettingsSection({ ctx }: { ctx: MailControlContext }) {
  const { t } = useTranslation();
  const uid = useId();
  const { save, isPending } = useIntegrationSectionSave(ctx);
  const storedPc = ctx.config.platformConfig;
  const stored = gateValuesOf(storedPc);
  const [edit, setEdit] = useState<Edit | null>(null);
  // An edit survives a new version: the keys the user changed are re-applied to it.
  const values = edit ? rebaseRecord(edit.draft, edit.base, stored) : stored;
  const conversation = emailMode(storedPc) === "conversation";
  const editable = ctx.access.canEdit && !ctx.disabled;
  // Compared as the backend reads them: a box ticked off and on again, or a cap
  // typed as its default, changes nothing. requireAuthentication is always on in
  // conversation mode.
  const changedKeys = GATE_KEYS.filter(
    (key) => !(conversation && key === "requireAuthentication") && effective(values, key) !== effective(stored, key),
  );
  const editing = edit !== null && changedKeys.length > 0;
  const set = (key: GateKey, value: string) => setEdit({ draft: { ...values, [key]: value }, base: stored });
  const { onDirtyChange } = ctx;
  useEffect(() => {
    onDirtyChange?.(editing);
  }, [editing, onDirtyChange]);
  const requireAuthentication = conversation || effective(values, "requireAuthentication") !== "false";
  const labelClass = "text-xs font-medium";
  const hintClass = "text-[10px] text-muted-foreground";

  const apply = async () => {
    const pc: Record<string, string> = { ...storedPc };
    for (const key of changedKeys) {
      const value = values[key];
      if (value === undefined || value.trim() === "") delete pc[key];
      else pc[key] = value.trim();
    }
    const problems = emailConfigProblems(pc).filter((p) =>
      ["maxTurnsPerSenderPerDay", "dailyCostBudgetUsd", "ownerNotifyTooMany", "ownerNotifyInvalid", "maxRepliesPerThreadPerHour"].includes(p),
    );
    if (problems.length > 0) {
      toast.error(emailProblemMessage(problems[0]!, t));
      return;
    }
    // Kept after a refusal or a 409 (the reload re-applies it); dropped once saved.
    if ((await save((config) => ({ ...config, platformConfig: pc }))) === "saved") setEdit(null);
  };

  return (
    <div className="space-y-3">
      <label className="flex items-start gap-2 text-xs">
        <input
          type="checkbox"
          data-testid="mail-control-gate-require-auth"
          className="mt-0.5 h-3.5 w-3.5 rounded border-input accent-primary"
          checked={requireAuthentication}
          disabled={conversation || !editable}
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
        <div className="space-y-1">
          <label htmlFor={`${uid}-turns`} className={labelClass}>{t("emailChannel.maxTurnsPerSenderPerDay", "Turns per sender per day")}</label>
          <Input id={`${uid}-turns`} data-testid="mail-control-gate-max-turns" inputMode="numeric" disabled={!editable} value={values.maxTurnsPerSenderPerDay ?? ""} onChange={(e) => set("maxTurnsPerSenderPerDay", e.target.value)} placeholder={EMAIL_DEFAULTS.maxTurnsPerSenderPerDay} />
          <p className={hintClass}>{t("emailChannel.maxTurnsHint", "0 means no limit.")}</p>
        </div>
        <div className="space-y-1">
          <label htmlFor={`${uid}-budget`} className={labelClass}>{t("emailChannel.dailyCostBudgetUsd", "Daily cost budget (USD)")}</label>
          <Input id={`${uid}-budget`} data-testid="mail-control-gate-budget" inputMode="decimal" disabled={!editable} value={values.dailyCostBudgetUsd ?? ""} onChange={(e) => set("dailyCostBudgetUsd", e.target.value)} placeholder="5.00" />
          <p className={hintClass}>{t("emailChannel.dailyCostBudgetHint", "Empty means no budget. Mail over budget stays in the mailbox for the next day.")}</p>
        </div>
      </div>
      <div className="space-y-1">
        <label htmlFor={`${uid}-owners`} className={labelClass}>{t("emailChannel.ownerNotifyAddresses", "Owner notification addresses")}</label>
        <Input id={`${uid}-owners`} data-testid="mail-control-gate-owners" disabled={!editable} value={values.ownerNotifyAddresses ?? ""} onChange={(e) => set("ownerNotifyAddresses", e.target.value)} placeholder="ops@example.com" />
        <p className={hintClass}>{t("emailChannel.ownerNotifyHint", "Up to 5, comma-separated. They get one email a day when the integration stops on a budget, if the system mailer is configured.")}</p>
      </div>
      {conversation && (
        <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
          <div className="space-y-1">
            <label htmlFor={`${uid}-participants`} className={labelClass}>{t("emailChannel.threadParticipants", "Who may continue a thread")}</label>
            <select
              id={`${uid}-participants`}
              data-testid="mail-control-gate-participants"
              className="flex h-9 w-full rounded-lg border border-border bg-background px-3 text-sm disabled:opacity-60"
              disabled={!editable}
              value={effective(values, "threadParticipants")}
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
          </div>
          <div className="space-y-1">
            <label htmlFor={`${uid}-max-replies`} className={labelClass}>{t("emailChannel.maxRepliesPerThreadPerHour", "Replies per thread per hour")}</label>
            <Input id={`${uid}-max-replies`} data-testid="mail-control-gate-max-replies" inputMode="numeric" disabled={!editable} value={values.maxRepliesPerThreadPerHour ?? ""} onChange={(e) => set("maxRepliesPerThreadPerHour", e.target.value)} placeholder={EMAIL_DEFAULTS.maxRepliesPerThreadPerHour} />
          </div>
        </div>
      )}
      {editing && ctx.access.canEdit && (
        <div className="flex gap-2">
          <Button type="button" size="sm" data-testid="mail-control-gate-apply" disabled={ctx.disabled || isPending} onClick={() => void apply()}>
            {t("mailControl.gate.apply", "Apply gate settings")}
          </Button>
          <Button type="button" size="sm" variant="ghost" data-testid="mail-control-gate-discard" onClick={() => setEdit(null)}>
            {t("mailControl.discard", "Discard")}
          </Button>
        </div>
      )}
    </div>
  );
}
