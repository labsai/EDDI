import { useEffect, useState } from "react";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";
import { Button } from "@eddi/ui";
import { EmailApprovalFields } from "@/components/channels/email-approval-fields";
import { emailTargetProblems } from "@/lib/email-channel";
import { emailProblemMessage } from "@/lib/email-channel-messages";
import { changesSomething, rebaseList } from "@/lib/rebase-draft";
import type { ChannelTarget } from "@/lib/api/channels";
import { useIntegrationSectionSave } from "./use-integration-section-save";
import type { MailControlContext } from "./types";

interface Edit {
  draft: ChannelTarget[];
  /** The stored targets the edit was made against. */
  base: ChannelTarget[];
}

// The agent is part of the identity: an edit made for one agent must never carry over to
// another that took the same target name meanwhile.
const targetKey = (target: ChannelTarget) => `${target.name}|${target.type}|${target.targetId}`;

/**
 * The email approval gate of every saved AGENT target (email plan v3 §8.1),
 * applied on its own. A GROUP target cannot carry the gate (the backend refuses
 * it), so it is listed without controls. New targets get their policy where
 * they are created, in a target card of the Settings view.
 *
 * An edit survives a new version (another section's save, or a 409 that moved
 * the page on): the fields the user changed are re-applied to the targets the
 * new version stores.
 */
export function ApprovalPolicySection({ ctx }: { ctx: MailControlContext }) {
  const { t } = useTranslation();
  const { save, isPending } = useIntegrationSectionSave(ctx);
  const [edit, setEdit] = useState<Edit | null>(null);
  const stored = ctx.config.targets;
  const targets = edit ? rebaseList(edit.draft, edit.base, stored, targetKey) : stored;
  const editable = ctx.access.canEdit && !ctx.disabled;
  const editing = edit !== null && changesSomething(targets, stored);
  const { onDirtyChange } = ctx;
  useEffect(() => {
    onDirtyChange?.(editing);
  }, [editing, onDirtyChange]);

  if (stored.length === 0) {
    return <p className="text-xs text-muted-foreground" data-testid="mail-control-approval-none">{t("mailControl.approval.noTargets", "No targets yet: add one in the Settings view.")}</p>;
  }

  const apply = async () => {
    const problems = emailTargetProblems(targets, ctx.config.platformConfig);
    if (problems.length > 0) {
      toast.error(emailProblemMessage(problems[0]!, t));
      return;
    }
    // Kept after a refusal or a 409 (the reload re-applies it); dropped once saved.
    if ((await save((config) => ({ ...config, targets }))) === "saved") setEdit(null);
  };

  return (
    <div className="space-y-3">
      {targets.map((target, i) => (
        <div key={`${target.name}-${i}`} className="space-y-2" data-testid={`mail-control-approval-target-${i}`}>
          <p className="text-xs font-medium">
            {target.name || t("mailControl.approval.unnamed", "Unnamed target")}{" "}
            <span className="text-muted-foreground">· {target.type}</span>
          </p>
          {target.type === "AGENT" ? (
            <EmailApprovalFields
              target={target}
              index={i}
              disabled={!editable}
              onUpdate={(updated) => setEdit({ draft: targets.map((x, j) => (j === i ? updated : x)), base: stored })}
            />
          ) : (
            <p className="text-xs text-muted-foreground">{t("mailControl.approval.groupTarget", "A group target has no email approval gate; its members' own approvals apply.")}</p>
          )}
        </div>
      ))}
      {editing && ctx.access.canEdit && (
        <div className="flex gap-2">
          <Button type="button" size="sm" data-testid="mail-control-approval-apply" disabled={ctx.disabled || isPending} onClick={() => void apply()}>
            {t("mailControl.approval.apply", "Apply approval changes")}
          </Button>
          <Button type="button" size="sm" variant="ghost" data-testid="mail-control-approval-discard" onClick={() => setEdit(null)}>
            {t("mailControl.discard", "Discard")}
          </Button>
        </div>
      )}
    </div>
  );
}
