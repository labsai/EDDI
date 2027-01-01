import type { AuthUser } from "@eddi/app-kit/components/auth/auth-context";
import type { PendingToolCallView } from "@eddi/app-kit/lib/api/hitl";
import { REDACTION_MARKER } from "@eddi/app-kit/lib/hitl-format-args";

/** The reference the backend replaces with the token of whoever the call runs as. */
const CALLER_TOKEN = "${caller:token}";

/**
 * Whether a gated call goes out with the credentials of the person who approves
 * it (docs/hitl.md, "Whose credentials a resumed turn carries").
 *
 * - `yes`: a header holds `${caller:token}`.
 * - `maybe`: a header's value is redacted. The server hides `Authorization` by
 *   name, whatever it holds, so the Platform Operator's own calls arrive like
 *   this and cannot be told from a stored key.
 * - `no`: neither.
 */
export function callerCredentialUse(
  calls: readonly Pick<PendingToolCallView, "requestPreview">[],
): "yes" | "maybe" | "no" {
  const values = calls.flatMap((call) => Object.values(call.requestPreview?.headers ?? {}));
  if (values.some((value) => value?.includes(CALLER_TOKEN))) return "yes";
  return values.some((value) => value?.includes(REDACTION_MARKER)) ? "maybe" : "no";
}

/** Whether `userId`, as the conversation records it, is the signed-in user. */
export function isSignedInUser(userId: string | null | undefined, user: AuthUser | null): boolean {
  if (!userId || !user) return false;
  return userId === user.username || userId === user.sub;
}
