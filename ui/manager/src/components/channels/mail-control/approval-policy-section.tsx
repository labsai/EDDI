import { useEffect, useState } from "react";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";
import { Button } from "@eddi/ui";
import { EmailApprovalFields } from "@/components/channels/email-approval-fields";
import { emailTargetProblems } from "@/lib/email-channel";
import { approvalConflictList, emailProblemMessage } from "@/lib/email-channel-messages";
import { changedApprovalFields, type PolicyConflict } from "@/lib/channel-platform-config";
import { changesSomething, rebaseList } from "@/lib/rebase-draft";
import type { ChannelTarget } from "@/lib/api/channels";
import { useIntegrationSectionSave } from "./use-integration-section-save";
import type { MailControlContext } from "./types";

/** An edit that found no stored target any more, and the targets stored when it was made. */
interface Unmatched extends PolicyConflict {
  type: string;
  targetId: string;
  known: string[];
}

interface Edit {
  draft: ChannelTarget[];
  /** The stored targets the edit was made against. */
  base: ChannelTarget[];
  /** Targets whose edit found no stored target any more, from an earlier version. */
  unmatched: Unmatched[];
}

// The agent is part of the identity: an edit made for one agent must never carry over to
// another that took the same target name meanwhile.
const targetKey = (target: ChannelTarget) => `${target.name}|${target.type}|${target.targetId}`;

/**
 * What is still unresolved once `applied` was saved over `stored`: a field the user set again on
 * the target that replaced the edited one is settled. That is the target with its name (another
 * agent), or one with its agent that was not there before (renamed). When several could be it,
 * nothing is settled: only the user knows which one it is.
 */
function stillUnmatched(unmatched: Unmatched[], applied: ChannelTarget[], stored: ChannelTarget[]): Unmatched[] {
  return unmatched
    .map((entry) => {
      const candidates = stored.flatMap((target, i) =>
        target.name === entry.name || (target.type === entry.type && target.targetId === entry.targetId && !entry.known.includes(targetKey(target))) ? [i] : [],
      );
      const settled = candidates.length === 1 ? changedApprovalFields(applied[candidates[0]!]!, stored[candidates[0]!]) : [];
      return { ...entry, fields: entry.fields.filter((field) => !settled.some((done) => done === field)) };
    })
    .filter((entry) => entry.fields.length > 0);
}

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
  // Edited targets the stored version no longer holds (renamed, removed, another agent): never
  // applied to something else, but said, and unresolved until the user acts on it.
  const unmatched = edit
    ? [
        ...edit.unmatched,
        ...edit.draft
          .map((target, i) => ({
            name: target.name, type: target.type, targetId: target.targetId,
            fields: changedApprovalFields(target, edit.base[i]), known: edit.base.map(targetKey),
          }))
          .filter((entry, i) => entry.fields.length > 0 && !stored.some((now) => targetKey(now) === targetKey(edit.draft[i]!))),
      ]
    : [];
  const editable = ctx.access.canEdit && !ctx.disabled;
  const changed = edit !== null && changesSomething(targets, stored);
  const editing = changed || unmatched.length > 0;
  const { onDirtyChange } = ctx;
  useEffect(() => {
    // An edit that fits no target any more cannot be applied, so it must not hold up a save.
    onDirtyChange?.(editing, changed);
  }, [editing, changed, onDirtyChange]);

  if (stored.length === 0 && unmatched.length === 0) {
    return <p className="text-xs text-muted-foreground" data-testid="mail-control-approval-none">{t("mailControl.approval.noTargets", "No targets yet: add one in the Settings view.")}</p>;
  }

  const apply = async () => {
    const problems = emailTargetProblems(targets, ctx.config.platformConfig);
    if (problems.length > 0) {
      toast.error(emailProblemMessage(problems[0]!, t));
      return;
    }
    // Kept after a refusal or a 409 (the reload re-applies it); dropped once saved.
    if ((await save((config) => ({ ...config, targets }))) === "saved") {
      // What was not applied, nor set again on the target that took its place, stays unresolved.
      const open = stillUnmatched(unmatched, targets, stored);
      setEdit(open.length > 0 ? { draft: stored, base: stored, unmatched: open } : null);
    }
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
              onUpdate={(updated) => setEdit({ draft: targets.map((x, j) => (j === i ? updated : x)), base: stored, unmatched })}
            />
          ) : (
            <p className="text-xs text-muted-foreground">{t("mailControl.approval.groupTarget", "A group target has no email approval gate; its members' own approvals apply.")}</p>
          )}
        </div>
      ))}
      {unmatched.length > 0 && (
        <p role="alert" className="rounded-lg border border-warning/40 bg-warning/5 px-3 py-2 text-xs" data-testid="mail-control-approval-unmatched">
          {t("mailControl.approval.unmatched", {
            targets: approvalConflictList(unmatched, t),
            defaultValue: "Your unapplied approval changes no longer fit a stored target, because it was renamed, removed or given another agent: {{targets}}. Make the change again on the current target, or discard.",
          })}
        </p>
      )}
      {editing && ctx.access.canEdit && (
        <div className="flex gap-2">
          <Button type="button" size="sm" data-testid="mail-control-approval-apply" disabled={ctx.disabled || isPending || !changed} onClick={() => void apply()}>
            {t("mailControl.approval.apply", "Apply approval changes")}
          </Button>
          <Button type="button" size="sm" variant="ghost" disabled={isPending} data-testid="mail-control-approval-discard" onClick={() => setEdit(null)}>
            {t("mailControl.discard", "Discard")}
          </Button>
        </div>
      )}
    </div>
  );
}
