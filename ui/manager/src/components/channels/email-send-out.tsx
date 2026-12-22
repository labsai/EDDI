import { useEffect, useId, useState } from "react";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";
import { ShieldAlert } from "lucide-react";
import { Button } from "@eddi/ui";
import { Input } from "@eddi/app-kit/components/ui/input";
import { getErrorMessage, isApiError } from "@eddi/app-kit/lib/api-client";
import { useUnsavedChangesGuard } from "@eddi/app-kit/hooks/use-unsaved-changes-guard";
import { useEmailSendOut, useUpdateEmailSendOut } from "@/hooks/use-channels";
import { toastChannelWarnings } from "@/lib/email-channel-messages";
import { draftOf, invalidMaxPerDay, settingsOf, splitEntries, type SendOutDraft as Draft } from "@/lib/email-send-out";

/**
 * Send-out to third parties of a saved email integration (email plan v3 §10):
 * the only addresses a send-out agent may mail, and how a send is approved.
 * Applied on its own, as a new version, audited with the reason — like the
 * sender lists and roles, and disabled while the page holds unsaved changes.
 */
export function EmailSendOutEditor({
  integrationId,
  canEdit = true,
  disabled = false,
  onChanged,
  onUnappliedChange,
}: {
  integrationId: string;
  canEdit?: boolean;
  disabled?: boolean;
  onChanged: (version: number) => void;
  /** Whether the form holds an edit not applied yet (the page refuses its own Save meanwhile). */
  onUnappliedChange?: (unapplied: boolean) => void;
}) {
  const { t } = useTranslation();
  const uid = useId();
  const { data, isLoading, isError, error, refetch } = useEmailSendOut(integrationId);
  const mutation = useUpdateEmailSendOut();
  const [draft, setDraft] = useState<Draft | null>(null);
  // The version the draft was started against: Apply sends it, never a newer one a refetch
  // brought, so another administrator's change meanwhile is answered with a 409 instead of
  // being overwritten by this draft.
  const [baseVersion, setBaseVersion] = useState<number | null>(null);
  const [reason, setReason] = useState("");
  const unapplied = canEdit && draft !== null && data !== undefined && JSON.stringify(draft) !== JSON.stringify(draftOf(data.sendOut, data.internalDomains ?? []));
  useUnsavedChangesGuard(unapplied);
  useEffect(() => {
    onUnappliedChange?.(unapplied);
    return () => onUnappliedChange?.(false);
  }, [unapplied, onUnappliedChange]);

  if (isError && !data) {
    return (
      <div className="space-y-2" role="alert" data-testid="email-send-out-error">
        <p className="text-xs text-destructive">{getErrorMessage(error)}</p>
        <Button type="button" variant="outline" size="sm" onClick={() => void refetch()}>
          {t("common.retry", "Retry")}
        </Button>
      </div>
    );
  }
  if (isLoading || !data) {
    return <p className="text-xs text-muted-foreground">{t("emailSendOut.loading", "Loading the send-out settings…")}</p>;
  }

  const stored = draftOf(data.sendOut, data.internalDomains ?? []);
  const current = draft ?? stored;
  const editing = draft !== null && JSON.stringify(draft) !== JSON.stringify(stored);
  const recipients = data.sendOut?.outboundRecipients ?? [];
  const on = (data.sendOut?.enabled ?? false) && recipients.length > 0;
  const update = (patch: Partial<Draft>) => {
    if (draft === null) setBaseVersion(data.version);
    setDraft({ ...current, ...patch });
  };
  const maxInvalid = invalidMaxPerDay(current.maxPerDay);
  // Nothing is edited while Apply runs: the answer settles exactly what was submitted.
  const locked = disabled || mutation.isPending;

  const apply = async () => {
    const submitted = JSON.stringify(current);
    try {
      const result = await mutation.mutateAsync({
        id: integrationId,
        change: {
          expectedVersion: baseVersion ?? data.version,
          sendOut: settingsOf(current),
          internalDomains: splitEntries(current.domains),
          reason: reason.trim() || undefined,
        },
      });
      // Only what was applied is cleared: a field typed while the request ran stays.
      setDraft((now) => (now !== null && JSON.stringify(now) === submitted ? null : now));
      // A draft that still differs was built on what this Apply wrote, never on a later
      // version a refetch may bring: another administrator's change is then a 409.
      setBaseVersion(result.version);
      setReason("");
      if (result.changed) {
        toast.success(t("emailSendOut.saved", { version: result.version, defaultValue: "Send-out settings saved as version {{version}}." }));
        toastChannelWarnings(result.warnings ?? [], t);
        onChanged(result.version);
      } else {
        toast.info(t("emailSendOut.nothingChanged", "Nothing changed."));
      }
    } catch (err) {
      if (isApiError(err) && err.status === 409) {
        toast.error(t("emailSendOut.conflict", "Someone changed this integration meanwhile. The settings were reloaded; check them and apply again."));
        setDraft(null);
        setBaseVersion(null);
        await refetch();
        return;
      }
      toast.error(getErrorMessage(err));
    }
  };

  return (
    <div className="space-y-3 sm:col-span-2" data-testid="email-send-out">
      <span className="text-xs font-medium">{t("emailSendOut.title", "Send-out to third parties")}</span>
      <p className="text-[10px] text-muted-foreground" data-testid="email-send-out-summary">
        {on
          ? t("emailSendOut.summaryOn", {
              patterns: recipients.length,
              defaultValue: "On: a send-out target may mail {{patterns}} allowed address patterns; every send outside the internal domains waits for a person's approval.",
            })
          : t("emailSendOut.summaryOff", "Off: no agent of this integration can mail anyone but the sender.")}
      </p>
      {canEdit && (
        <>
          <label className="flex items-center gap-2 text-xs">
            <input
              type="checkbox"
              data-testid="email-send-out-enabled"
              checked={current.enabled}
              disabled={locked}
              onChange={(e) => update({ enabled: e.target.checked })}
            />
            {t("emailSendOut.enabled", "Allow send-out")}
          </label>
          <label htmlFor={`${uid}-recipients`} className="text-xs font-medium">
            {t("emailSendOut.recipients", "Outbound recipients (one per line)")}
          </label>
          <textarea
            id={`${uid}-recipients`}
            data-testid="email-send-out-recipients"
            className="h-24 w-full rounded-md border border-border bg-background p-2 font-mono text-xs"
            value={current.recipients}
            disabled={locked}
            spellCheck={false}
            placeholder="jane@customer.com&#10;*@customer.com"
            onChange={(e) => update({ recipients: e.target.value })}
          />
          <p className="flex items-start gap-1 text-[10px] text-muted-foreground">
            <ShieldAlert className="h-3.5 w-3.5 shrink-0 text-warning" />
            {t(
              "emailSendOut.recipientsHint",
              "The agent can never mail an address outside this list; prefer exact addresses over *@domain. The requester is copied by the engine, never by the agent.",
            )}
          </p>
          <label htmlFor={`${uid}-domains`} className="text-xs font-medium">
            {t("emailSendOut.internalDomains", "Internal domains (one per line)")}
          </label>
          <textarea
            id={`${uid}-domains`}
            data-testid="email-send-out-domains"
            className="h-16 w-full rounded-md border border-border bg-background p-2 font-mono text-xs"
            value={current.domains}
            disabled={locked}
            spellCheck={false}
            placeholder="company.com&#10;*.company.com"
            onChange={(e) => update({ domains: e.target.value })}
          />
          <div className="grid gap-2 sm:grid-cols-3">
            <div className="space-y-1">
              <label htmlFor={`${uid}-internal`} className="text-xs font-medium">{t("emailSendOut.approveInternal", "Approve internal sends")}</label>
              <select
                id={`${uid}-internal`}
                data-testid="email-send-out-approve-internal"
                className="flex h-8 w-full rounded-lg border border-border bg-background px-2 text-sm"
                value={current.approveInternal}
                disabled={locked}
                onChange={(e) => update({ approveInternal: e.target.value as Draft["approveInternal"] })}
              >
                <option value="every">{t("emailSendOut.approve.every", "Every send")}</option>
                <option value="new">{t("emailSendOut.approve.new", "The first send to an address")}</option>
                <option value="never">{t("emailSendOut.approve.never", "Never")}</option>
              </select>
            </div>
            <div className="space-y-1">
              <label htmlFor={`${uid}-max`} className="text-xs font-medium">{t("emailSendOut.maxPerDay", "Sends per day")}</label>
              <Input
                id={`${uid}-max`}
                data-testid="email-send-out-max"
                className="h-8 text-sm"
                inputMode="numeric"
                value={current.maxPerDay}
                disabled={locked}
                placeholder="20"
                aria-invalid={maxInvalid}
                onChange={(e) => update({ maxPerDay: e.target.value })}
              />
              {maxInvalid && (
                <p className="text-[10px] text-destructive" role="alert" data-testid="email-send-out-max-invalid">
                  {t("emailSendOut.maxPerDayInvalid", "A whole number from 1 to 500, or empty to keep the current cap.")}
                </p>
              )}
            </div>
            <div className="space-y-1">
              <label htmlFor={`${uid}-window`} className="text-xs font-medium">{t("emailSendOut.replyWindow", "Answers accepted for")}</label>
              <Input
                id={`${uid}-window`}
                data-testid="email-send-out-window"
                className="h-8 font-mono text-sm"
                value={current.replyWindow}
                disabled={locked}
                placeholder="P14D"
                onChange={(e) => update({ replyWindow: e.target.value })}
              />
            </div>
          </div>
          <p className="text-[10px] text-muted-foreground">
            {t("emailSendOut.externalAlways", "A send to an address outside the internal domains is always approved by a person, bound to its recipient, subject and body.")}
          </p>
          <label className="flex items-center gap-2 text-xs">
            <input type="checkbox" data-testid="email-send-out-copy" checked={current.copyRequester} disabled={locked}
              onChange={(e) => update({ copyRequester: e.target.checked })} />
            {t("emailSendOut.copyRequester", "Copy the requester (Cc)")}
          </label>
          <label className="flex items-center gap-2 text-xs">
            <input type="checkbox" data-testid="email-send-out-replies" checked={current.allowReplies} disabled={locked}
              onChange={(e) => update({ allowReplies: e.target.checked })} />
            {t("emailSendOut.allowReplies", "Accept the recipient's answer (in its own conversation, without tools, held for approval)")}
          </label>
          {disabled && (
            <p className="text-[10px] text-muted-foreground" data-testid="email-send-out-disabled">
              {t("emailSendOut.saveFirst", "Save or discard your other changes first; the send-out settings are applied on their own.")}
            </p>
          )}
          {editing && (
            <div className="space-y-2 rounded-lg border border-border/60 p-3">
              <label htmlFor={`${uid}-reason`} className="text-xs font-medium">{t("emailSendOut.reason", "Why (for the audit log)")}</label>
              <Input
                id={`${uid}-reason`}
                data-testid="email-send-out-reason"
                value={reason}
                maxLength={500}
                disabled={mutation.isPending}
                onChange={(e) => setReason(e.target.value)}
              />
              <div className="flex gap-2">
                <Button type="button" size="sm" data-testid="email-send-out-apply" disabled={disabled || mutation.isPending || maxInvalid} onClick={() => void apply()}>
                  {t("emailSendOut.apply", "Apply send-out changes")}
                </Button>
                <Button type="button" size="sm" variant="ghost" disabled={mutation.isPending} onClick={() => { setDraft(null); setBaseVersion(null); setReason(""); }}>
                  {t("emailSendOut.discard", "Discard")}
                </Button>
              </div>
            </div>
          )}
        </>
      )}
    </div>
  );
}
