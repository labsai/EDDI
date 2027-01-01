import type { TFunction } from "i18next";
import { getErrorMessage, isApiError } from "@eddi/app-kit/lib/api-client";
import { CascadeReferenceError, CascadeSaveError } from "@eddi/app-kit/lib/api/cascade-save";

/** The backend's `RedactionMarkerGuard` refusal: the document was read through a redacted view. */
export function isRedactionRefusal(err: unknown): boolean {
  return isApiError(err) && err.status === 400 && /redaction marker/i.test(err.message);
}

/** Why a configuration with a credential hidden from the reader cannot be saved, and what to do. */
export function redactedCredentialText(t: TFunction): string {
  return t(
    "editor.redactedCredential",
    "This configuration contains a credential you cannot see (shown as “<redacted: …>”), so it cannot be saved as it is. Replace that text with a vault reference or a new credential, or ask an administrator to move the credential into the vault.",
  );
}

/**
 * The message to show for a failed config save, translated where the failure is
 * one the cascade itself detected (`CascadeReferenceError`), and the usual
 * `getErrorMessage` text otherwise.
 *
 * Each key is spelled out rather than built from the code, so the i18n gate can
 * see every one of them.
 */
export function describeSaveError(err: unknown, t: TFunction): string {
  if (isRedactionRefusal(err instanceof CascadeSaveError ? err.cause : err)) {
    return redactedCredentialText(t);
  }
  if (!(err instanceof CascadeReferenceError)) {
    return getErrorMessage(err);
  }
  const p = err.params;
  switch (err.code) {
    case "workflowChanged":
      return t(
        "cascadeSave.workflowChanged",
        "Workflow {{workflowId}} changed elsewhere (now version {{current}}, this page has version {{version}}). Reload the page. Nothing was saved.",
        p,
      );
    case "agentChanged":
      return t(
        "cascadeSave.agentChanged",
        "Agent {{agentId}} changed elsewhere (now version {{current}}, this page has version {{version}}). Reload the page. Nothing was saved.",
        p,
      );
    case "workflowMissingResource":
      return t(
        "cascadeSave.workflowMissingResource",
        "Workflow {{workflowId}} (version {{version}}) does not reference {{resource}}, so saving it here would not change the agent. Nothing was saved.",
        p,
      );
    case "agentWorkflowMismatch":
      return t(
        "cascadeSave.agentWorkflowMismatch",
        "Agent {{agentId}} (version {{version}}) uses workflow {{workflowId}} at version {{found}}, but this page was opened at version {{expected}}. Nothing was saved. Update the agent to use the new workflow version, or open version {{found}}.",
        p,
      );
    case "agentMissingWorkflow":
      return t(
        "cascadeSave.agentMissingWorkflow",
        "Agent {{agentId}} (version {{version}}) does not reference workflow {{workflowId}}. Nothing was saved.",
        p,
      );
  }
}
