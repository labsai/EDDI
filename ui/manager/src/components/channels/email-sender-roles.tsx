import { useEffect, useId, useState } from "react";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";
import { AlertTriangle } from "lucide-react";
import { Button } from "@eddi/ui";
import { Input } from "@eddi/app-kit/components/ui/input";
import { getErrorMessage, isApiError } from "@eddi/app-kit/lib/api-client";
import { useEmailRoles, useUpdateEmailRoles } from "@/hooks/use-channels";
import { toastChannelWarnings } from "@/lib/email-channel-messages";
import type { EmailRolePolicy } from "@/lib/api/channels";
import { parseRolesDocument, type RolesDocument } from "@/lib/email-roles";
import { rebaseRecord } from "@/lib/rebase-draft";

function toText(doc: RolesDocument): string {
  return JSON.stringify(doc, null, 2);
}

/**
 * The edit `text` (made against `base`) re-applied to `stored`: the role list
 * is one ordered value (first match wins), the policies are re-applied role by
 * role. Text that does not parse is kept as typed.
 */
function rebaseRoles(text: string, base: RolesDocument, stored: RolesDocument): string {
  const draft = parseRolesDocument(text);
  if (!draft || JSON.stringify(base) === JSON.stringify(stored)) return text;
  return toText({
    senderRoles: JSON.stringify(draft.senderRoles) === JSON.stringify(base.senderRoles) ? stored.senderRoles : draft.senderRoles,
    rolePolicies: rebaseRecord(draft.rolePolicies, base.rolePolicies, stored.rolePolicies),
  });
}

/** Whether a policy gives a role something that rests on sender authentication. */
function isPowerful(policy: EmailRolePolicy | undefined): boolean {
  return !policy || policy.tools === undefined || policy.tools.length > 0;
}

/**
 * The sender roles of a saved email integration (email plan v3 §9): who a
 * sender is — bound to an authenticated sender only — and what that role may
 * reach. Applied on their own, as a new version, audited with the reason.
 * Disabled while the page holds unsaved changes, as the sender lists are.
 */
/**
 * The version an apply expects. A newer version that left the roles as the edit
 * found them (another section's save) is the one to apply against; one that
 * changed the roles is not: sending the version the edit started from gets the
 * backend's 409, so another administrator's change is answered, never overwritten.
 */
function expectedVersionFor(edit: { conflictBase: RolesDocument; baseVersion: number } | null, stored: RolesDocument | null, latest: number): number {
  if (!edit || !stored) return latest;
  return toText(edit.conflictBase) === toText(stored) ? latest : edit.baseVersion;
}

export function EmailSenderRolesEditor({
  integrationId,
  canEdit = true,
  disabled = false,
  versionLoading = false,
  onChanged,
  onDirtyChange,
}: {
  integrationId: string;
  /** The caller may edit the integration; without it only the summary is shown. */
  canEdit?: boolean;
  disabled?: boolean;
  /** Disabled only while a saved version loads: there is nothing for the user to save first. */
  versionLoading?: boolean;
  onChanged: (version: number) => void;
  /** Whether the JSON holds an edit not applied yet. */
  onDirtyChange?: (dirty: boolean) => void;
}) {
  const { t } = useTranslation();
  const uid = useId();
  const { data, isLoading, isError, error, refetch } = useEmailRoles(integrationId);
  const mutation = useUpdateEmailRoles();
  // The edit and the stored roles it was made against, so a newer version
  // (another section's save, the reload after a 409) gets the edit re-applied.
  // `base` is what the text is rebased from; `conflictBase` and `baseVersion` are what the first
  // keystroke was made against and stay until a 409 reload is acknowledged: continued typing
  // must not hide another administrator's change to the roles.
  const [edit, setEdit] = useState<{ text: string; base: RolesDocument; conflictBase: RolesDocument; baseVersion: number } | null>(null);
  const [reason, setReason] = useState("");
  const storedDoc: RolesDocument | null = data ? { senderRoles: data.senderRoles, rolePolicies: data.rolePolicies } : null;
  const text = edit && storedDoc ? rebaseRoles(edit.text, edit.base, storedDoc) : null;
  const dirty = text !== null && storedDoc !== null && text !== toText(storedDoc);
  useEffect(() => {
    onDirtyChange?.(dirty);
  }, [dirty, onDirtyChange]);
  const setText = (value: string | null) =>
    setEdit(
      value === null || !storedDoc || !data
        ? null
        : { text: value, base: storedDoc, conflictBase: edit?.conflictBase ?? storedDoc, baseVersion: edit?.baseVersion ?? data.version },
    );

  if (isError && !data) {
    return (
      <div className="space-y-2" role="alert" data-testid="email-roles-error">
        <p className="text-xs text-destructive">{getErrorMessage(error)}</p>
        <Button type="button" variant="outline" size="sm" onClick={() => void refetch()}>
          {t("common.retry", "Retry")}
        </Button>
      </div>
    );
  }
  if (isLoading || !data) {
    return <p className="text-xs text-muted-foreground">{t("emailRoles.loading", "Loading the sender roles…")}</p>;
  }

  const stored: RolesDocument = storedDoc ?? { senderRoles: data.senderRoles, rolePolicies: data.rolePolicies };
  const current = text ?? toText(stored);
  const parsed = parseRolesDocument(current);
  const editing = text !== null && text !== toText(stored);
  const powerful = data.senderRoles.filter((r) => isPowerful(data.rolePolicies[r.role]));
  // Roles apply as soon as either list is non-empty: a lone default/anonymous
  // policy is a restriction too (the backend's EmailControl.isActive).
  const policyNames = Object.keys(data.rolePolicies ?? {});
  const active = data.senderRoles.length > 0 || policyNames.length > 0;
  const builtInPolicies = policyNames.filter((name) => !data.senderRoles.some((r) => r.role === name));

  const apply = async () => {
    if (!parsed) {
      toast.error(t("emailRoles.invalidJson", "The roles must be a JSON object with senderRoles and rolePolicies."));
      return;
    }
    try {
      const result = await mutation.mutateAsync({
        id: integrationId,
        change: { expectedVersion: expectedVersionFor(edit, storedDoc, data.version), ...parsed, reason: reason.trim() || undefined },
      });
      setText(null);
      setReason("");
      if (result.changed) {
        toast.success(t("emailRoles.saved", { version: result.version, defaultValue: "Sender roles saved as version {{version}}." }));
        toastChannelWarnings(result.warnings ?? [], t);
        onChanged(result.version);
      } else {
        toast.info(t("emailRoles.nothingChanged", "Nothing changed."));
      }
    } catch (err) {
      if (isApiError(err) && err.status === 409) {
        // The edit is kept and re-applied to the roles the reload brings.
        toast.error(t("emailRoles.conflict", "Someone changed this integration meanwhile. The roles were reloaded; check them and apply again."));
        // The reload is what the edit is now made against: the rebased text stays, the next apply is no longer refused.
        const reloaded = (await refetch()).data;
        if (reloaded) {
          const doc: RolesDocument = { senderRoles: reloaded.senderRoles, rolePolicies: reloaded.rolePolicies };
          setEdit((prev) => (prev ? { text: rebaseRoles(prev.text, prev.base, doc), base: doc, conflictBase: doc, baseVersion: reloaded.version } : prev));
        }
        return;
      }
      toast.error(getErrorMessage(err));
    }
  };

  return (
    <div className="space-y-3 sm:col-span-2" data-testid="email-sender-roles">
      <span className="text-xs font-medium">{t("emailRoles.title", "Sender roles")}</span>
      {!active ? (
        <p className="text-[10px] text-muted-foreground" data-testid="email-roles-none">
          {t("emailRoles.none", "No roles: every allowed sender reaches every target with the agent's own tools.")}
        </p>
      ) : (
        <ul className="space-y-1 text-xs" data-testid="email-roles-summary">
          {data.senderRoles.map((r) => {
            const policy = data.rolePolicies[r.role];
            if (!policy) {
              // A role without a policy refuses its senders' mail (blocked:role_without_policy);
              // the fallbacks below are for a policy that exists and omits a field.
              return (
                <li key={r.role} data-testid={`email-role-blocked-${r.role}`}>
                  <span className="font-medium">{r.role}</span>{" "}
                  <span className="text-destructive">
                    {r.senders.join(", ")} → {t("emailRoles.noPolicy", "no policy: mail from this role is blocked")}
                  </span>
                </li>
              );
            }
            return (
              <li key={r.role}>
                <span className="font-medium">{r.role}</span>{" "}
                <span className="text-muted-foreground">
                  {t("emailRoles.summary", {
                    senders: r.senders.join(", "),
                    targets: policy?.targets?.join(", ") ?? "*",
                    tools: policy?.tools === undefined ? t("emailRoles.agentTools", "the agent's tools") : policy.tools.join(", ") || "—",
                    defaultValue: "{{senders}} → targets: {{targets}}; tools: {{tools}}",
                  })}
                </span>
              </li>
            );
          })}
          {builtInPolicies.map((name) => {
            const policy = data.rolePolicies[name];
            return (
              <li key={name}>
                <span className="font-medium">{name}</span>{" "}
                <span className="text-muted-foreground">
                  {t("emailRoles.summary", {
                    senders: name === "anonymous" ? t("emailRoles.unauthenticated", "unauthenticated mail") : t("emailRoles.otherSenders", "other authenticated senders"),
                    targets: policy?.targets?.join(", ") ?? "*",
                    tools: name === "anonymous" ? "—" : policy?.tools === undefined ? t("emailRoles.agentTools", "the agent's tools") : policy.tools.join(", ") || "—",
                    defaultValue: "{{senders}} → targets: {{targets}}; tools: {{tools}}",
                  })}
                </span>
              </li>
            );
          })}
        </ul>
      )}
      {powerful.length > 0 && (
        <p className="flex items-start gap-1 text-[10px] text-muted-foreground" data-testid="email-roles-trust">
          <AlertTriangle className="h-3.5 w-3.5 shrink-0 text-warning" />
          {t(
            "emailRoles.trust",
            "A role trusts the sender's domain signature (DKIM): it rests on your mail provider preventing one person from sending as another (aliases, shared mailboxes, \"send as\"). Run the self-test to check the domain.",
          )}
        </p>
      )}
      {canEdit && (<>
      <label htmlFor={`${uid}-json`} className="text-xs font-medium">
        {t("emailRoles.editLabel", "Roles and policies (JSON)")}
      </label>
      <textarea
        id={`${uid}-json`}
        data-testid="email-roles-json"
        className="h-48 w-full rounded-md border border-border bg-background p-2 font-mono text-xs"
        value={current}
        disabled={disabled || mutation.isPending}
        spellCheck={false}
        onChange={(e) => {
          setText(e.target.value);
        }}
      />
      <p className="text-[10px] text-muted-foreground">
        {t(
          "emailRoles.hint",
          "First matching role wins. A role binds to an authenticated sender only; unauthenticated mail is 'anonymous' and gets no tools. A role can only narrow: targets, tools and a lower maxTurnsPerSenderPerDay. A conversation that an email started can never change these roles.",
        )}
      </p>
      {disabled && !versionLoading && (
        <p className="text-[10px] text-muted-foreground" data-testid="email-roles-disabled">
          {t("emailRoles.saveFirst", "Save or discard your other changes first; the sender roles are applied on their own.")}
        </p>
      )}
      {editing && (
        <div className="space-y-2 rounded-lg border border-border/60 p-3">
          {!parsed && (
            <p className="text-xs text-destructive" data-testid="email-roles-invalid">
              {t("emailRoles.invalidJson", "The roles must be a JSON object with senderRoles and rolePolicies.")}
            </p>
          )}
          <label htmlFor={`${uid}-reason`} className="text-xs font-medium">{t("emailRoles.reason", "Why (for the audit log)")}</label>
          <Input
            id={`${uid}-reason`}
            data-testid="email-roles-reason"
            value={reason}
            disabled={mutation.isPending}
            maxLength={500}
            onChange={(e) => setReason(e.target.value)}
          />
          <div className="flex gap-2">
            <Button type="button" size="sm" data-testid="email-roles-apply" disabled={disabled || mutation.isPending || !parsed} onClick={apply}>
              {t("emailRoles.apply", "Apply role changes")}
            </Button>
            <Button type="button" size="sm" variant="ghost" disabled={mutation.isPending} onClick={() => setText(null)} data-testid="email-roles-discard">
              {t("emailRoles.discard", "Discard")}
            </Button>
          </div>
        </div>
      )}
      </>)}
    </div>
  );
}
