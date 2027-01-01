import { useId, useState } from "react";
import { useTranslation } from "react-i18next";
import { X } from "lucide-react";
import { Badge, Button } from "@eddi/ui";
import { Input } from "@eddi/app-kit/components/ui/input";
import { isImeComposing } from "@eddi/app-kit/lib/ime";
import { APPROVAL_POLICIES, type ApprovalPolicy, type ChannelTarget } from "@/lib/api/channels";

/**
 * The email approval gate of one email AGENT target (email plan v3 §8.1): the
 * policy, the tools a mail turn may call without approval, and what a sender is
 * told when an approver rejects their mail.
 *
 * Used twice, on purpose with one component: in a target card of the channel
 * page (a draft, saved with the integration — where a new target gets its
 * policy) and in the Mail control tab (a saved target, applied on its own).
 * `disabled` shows the values without offering a change.
 */
export function EmailApprovalFields({
  target, index, onUpdate, disabled = false,
}: {
  target: ChannelTarget; index: number; onUpdate: (t: ChannelTarget) => void; disabled?: boolean;
}) {
  const { t } = useTranslation();
  const uid = useId();
  const [toolInput, setToolInput] = useState("");
  const policy: ApprovalPolicy = target.approvalPolicy ?? "none";
  const readOnly = target.readOnlyTools ?? [];

  const addTool = () => {
    const pattern = toolInput.trim();
    if (pattern && !readOnly.includes(pattern)) {
      onUpdate({ ...target, readOnlyTools: [...readOnly, pattern] });
    }
    setToolInput("");
  };
  const removeTool = (pattern: string) => {
    const next = readOnly.filter((p) => p !== pattern);
    onUpdate({ ...target, readOnlyTools: next.length > 0 ? next : undefined });
  };

  return (
    <div className="space-y-3 rounded-lg border border-border/40 p-3" data-testid={`target-approval-${index}`}>
      <div className="space-y-1">
        <label htmlFor={`${uid}-policy`} className="text-xs font-medium">{t("emailChannel.approval.policyLabel", "Approval before acting")}</label>
        <select
          id={`${uid}-policy`}
          data-testid={`target-approval-policy-${index}`}
          className="flex h-8 w-full rounded-lg border border-border bg-background px-2 text-sm disabled:opacity-60"
          value={policy}
          disabled={disabled}
          onChange={(e) => {
            const next = e.target.value as ApprovalPolicy;
            onUpdate({ ...target, approvalPolicy: next });
          }}
        >
          {APPROVAL_POLICIES.map((value) => (
            <option key={value} value={value}>{t(`emailChannel.approval.policy.${value}`, value)}</option>
          ))}
        </select>
        <p className="text-xs text-muted-foreground" data-testid={`target-approval-hint-${index}`}>
          {t(`emailChannel.approval.hint.${policy}`, "")}
        </p>
      </div>

      <div className="space-y-1">
        <label className="flex items-center gap-2 text-xs font-medium">
          <input
            type="checkbox"
            data-testid={`target-send-out-${index}`}
            checked={target.sendOutTarget === true}
            disabled={disabled}
            onChange={(e) => {
              const next = { ...target };
              if (e.target.checked) next.sendOutTarget = true;
              else delete next.sendOutTarget;
              onUpdate(next);
            }}
          />
          {t("emailChannel.approval.sendOutTarget", "Send-out target (this agent gets sendMail)")}
        </label>
        <p className="text-xs text-muted-foreground">
          {t("emailChannel.approval.sendOutTargetHint", "For senders whose role allows send-out, when send-out is on: the agent may mail an allowed outbound recipient, each external send approved by a person.")}
        </p>
      </div>

      {policy !== "none" && (
        <>
          <div className="space-y-1">
            {/* A label for the input only while the input is there; a heading otherwise. */}
            {disabled ? (
              <span className="block text-xs font-medium">{t("emailChannel.approval.readOnlyLabel", "Read-only tools")}</span>
            ) : (
              <label htmlFor={`${uid}-readonly`} className="text-xs font-medium">{t("emailChannel.approval.readOnlyLabel", "Read-only tools")}</label>
            )}
            <p className="text-xs text-muted-foreground">{t("emailChannel.approval.readOnlyHint", "Tool-approval patterns a mail may use without approval, such as http.get:* or lookup_order. {{productName}} cannot tell what changes something: list only tools that do not.")}</p>
            <div className="flex gap-1.5 flex-wrap">
              {readOnly.map((pattern) => (
                <Badge key={pattern} variant="secondary" className="text-xs gap-1 font-mono">
                  {pattern}
                  {!disabled && (
                    <button aria-label={t("common.removeItem", { item: pattern, defaultValue: "Remove {{item}}" })} onClick={() => removeTool(pattern)} className="hover:text-destructive"><X className="h-3 w-3" /></button>
                  )}
                </Badge>
              ))}
            </div>
            {!disabled && (
              <div className="flex gap-1">
                <Input id={`${uid}-readonly`} data-testid={`target-readonly-input-${index}`} className="h-7 text-xs font-mono" value={toolInput} onChange={(e) => setToolInput(e.target.value)} placeholder="http.get:*" onKeyDown={(e) => { if (isImeComposing(e)) return; if (e.key === "Enter") { e.preventDefault(); addTool(); } }} />
                <Button size="sm" variant="outline" className="h-7 text-xs" onClick={addTool}>{t("common.add", "Add")}</Button>
              </div>
            )}
          </div>
          {(policy === "firstContact" || policy === "everyTurn") && (
            <div className="space-y-1">
              <label htmlFor={`${uid}-rejected`} className="text-xs font-medium">{t("emailChannel.approval.rejectedReplyLabel", "Reply when rejected")}</label>
              <Input
                id={`${uid}-rejected`}
                data-testid={`target-rejected-reply-${index}`}
                className="h-8 text-sm"
                value={target.rejectedReply ?? ""}
                maxLength={2000}
                disabled={disabled}
                onChange={(e) => onUpdate({ ...target, rejectedReply: e.target.value === "" ? undefined : e.target.value })}
                placeholder={t("emailChannel.approval.rejectedReplyPlaceholder", "Your request was not approved.")}
              />
              <p className="text-xs text-muted-foreground">{t("emailChannel.approval.rejectedReplyHint", "Sent in conversation mode only; trigger mode never replies.")}</p>
            </div>
          )}
        </>
      )}
    </div>
  );
}
