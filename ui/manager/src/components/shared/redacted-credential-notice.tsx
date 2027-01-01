import { useTranslation } from "react-i18next";
import { KeyRound } from "lucide-react";
import { holdsRedactedCredential } from "@eddi/app-kit/lib/redacted-document";
import { redactedCredentialText } from "@/lib/save-error";

/** Says before the first edit that a hidden credential keeps this document from being saved as it is. */
export function RedactedCredentialNotice({ document }: { document: unknown }) {
  const { t } = useTranslation();
  if (!holdsRedactedCredential(document)) return null;
  return (
    <div
      role="note"
      className="flex items-start gap-2 rounded-lg border border-warn-300 bg-warn-50 p-3 text-sm text-warn-800 dark:border-warn-800 dark:bg-warn-900/20 dark:text-warn-300"
      data-testid="redacted-credential-notice"
    >
      <KeyRound className="mt-0.5 h-4 w-4 shrink-0" aria-hidden="true" />
      <span>{redactedCredentialText(t)}</span>
    </div>
  );
}
