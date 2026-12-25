/**
 * What every marker of the backend's read-redaction starts with
 * (`ConfigSecretRedactor.MARKER_PREFIX`): a caller who is not an administrator
 * reads it in place of a plaintext credential, and no store accepts it back.
 */
const REDACTION_MARKER_PREFIX = "<redacted: ";

/** Whether a configuration was read through the redacted view and hides a credential. */
export function holdsRedactedCredential(document: unknown): boolean {
  if (typeof document === "string") return document.includes(REDACTION_MARKER_PREFIX);
  if (document === null || typeof document !== "object") return false;
  return Object.values(document).some(holdsRedactedCredential);
}
