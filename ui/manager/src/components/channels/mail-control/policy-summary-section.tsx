import { useTranslation } from "react-i18next";
import type { TFunction } from "i18next";
import { Button } from "@eddi/ui";
import { useEmailPolicy } from "@/hooks/use-channels";
import type { EmailPolicyStatement } from "@/lib/api/channels";
import type { MailControlContext } from "./types";

/** The statement groups, in the order the backend emits them (the prefix of each code). */
const GROUPS = [
  ["senders", "Who may write"],
  ["roles", "Sender roles"],
  ["targets", "Targets"],
  ["replies", "Replies"],
  ["sendOut", "Send-out"],
] as const;

/**
 * The subject of a role's sentences: the two reserved roles have a name of
 * their own, every other role is named as stored (data, never translated).
 */
function roleSubject(role: string, t: TFunction): string {
  if (role === "default") return t("mailControl.policy.subject.default", "Other authenticated senders (role default)");
  if (role === "anonymous") return t("mailControl.policy.subject.anonymous", "Unauthenticated senders (role anonymous)");
  return t("mailControl.policy.subject.role", "Role {{role}}", { role });
}

type ListFormatConstructor = new (
  language: string,
  options: { style: "long"; type: "conjunction" },
) => { format(items: readonly string[]): string };

/** A list joined the way the reader's language joins one ("a, b and c"). */
function joinList(items: string[], language: string, t: TFunction): string {
  if (items.length === 0) return t("mailControl.policy.listEmpty", "nothing");
  // Intl.ListFormat is ES2021; this app's `lib` is older, so it is typed here (as in ToolActivity).
  const ListFormat = (Intl as unknown as { ListFormat?: ListFormatConstructor }).ListFormat;
  try {
    if (!ListFormat) throw new Error("no Intl.ListFormat");
    return new ListFormat(language, { style: "long", type: "conjunction" }).format(items);
  } catch {
    // An unknown language tag, or a runtime without ListFormat.
    return items.join(", ");
  }
}

/**
 * One statement in the reader's language: `code` names the key, `params` fill
 * it, and the backend's English `text` is the fallback for a code this build
 * does not know yet.
 */
function renderStatement(statement: EmailPolicyStatement, t: TFunction, language: string): string {
  const values: Record<string, string | number> = {};
  for (const [name, value] of Object.entries(statement.params ?? {})) {
    values[name] = Array.isArray(value) ? joinList(value, language, t) : value;
  }
  const role = statement.params?.role;
  if (typeof role === "string") values.subject = roleSubject(role, t);
  return t(`mailControl.policy.statement.${statement.code}`, { ...values, defaultValue: statement.text });
}

/**
 * Policy summary (email plan v3 §11): who can do what by mail, in plain words,
 * derived by the backend from the stored version (`GET …/email-policy`, MCP
 * `read_email_policy`) — never from the page's unsaved draft. Read-only: every
 * sentence is changed in the section it describes.
 */
export function PolicySummarySection({ ctx }: { ctx: MailControlContext }) {
  const { t, i18n } = useTranslation();
  const policy = useEmailPolicy(ctx.integrationId, ctx.version);

  if (policy.isLoading) {
    return (
      <p className="text-xs text-muted-foreground" data-testid="mail-control-policy-loading">
        {t("mailControl.policy.loading", "Reading the policy…")}
      </p>
    );
  }
  if (policy.isError || !policy.data) {
    return (
      <div className="space-y-2 text-xs" data-testid="mail-control-policy-error">
        <p className="text-destructive">{t("mailControl.policy.error", "The policy summary could not be read.")}</p>
        <Button variant="outline" size="sm" onClick={() => policy.refetch()} data-testid="mail-control-policy-retry">
          {t("mailControl.policy.retry", "Try again")}
        </Button>
      </div>
    );
  }

  const statements = policy.data.summary.statements;
  return (
    <div className="space-y-3 text-xs" data-testid="mail-control-policy">
      {GROUPS.map(([group, fallback]) => {
        const inGroup = statements.filter((s) => s.code.startsWith(`${group}.`));
        if (inGroup.length === 0) return null;
        return (
          <div key={group} data-testid={`mail-control-policy-group-${group}`}>
            <h4 className="mb-1 font-medium">{t(`mailControl.policy.group.${group}`, fallback)}</h4>
            <ul className="list-disc space-y-0.5 ps-5 text-muted-foreground">
              {inGroup.map((statement, index) => (
                <li key={`${statement.code}-${index}`} data-testid={`mail-control-policy-statement-${statement.code}`} data-code={statement.code}>
                  {renderStatement(statement, t, i18n.language)}
                </li>
              ))}
            </ul>
          </div>
        );
      })}
      <p className="text-muted-foreground" data-testid="mail-control-policy-version">
        {t("mailControl.policy.storedOnly", "Describes the stored version {{version}}; edits not yet applied are not included.", {
          version: policy.data.version,
        })}
      </p>
    </div>
  );
}
