import { useTranslation } from "react-i18next";
import { toast } from "sonner";
import { getErrorMessage, isApiError } from "@eddi/app-kit/lib/api-client";
import { useUpdateChannel } from "@/hooks/use-channels";
import {
  getChannelCurrentVersion,
  parseChannelResourceUri,
  type ChannelIntegrationConfiguration,
} from "@/lib/api/channels";
import { withEmailFixedKeys } from "@/lib/email-channel";
import { toastChannelWarnings } from "@/lib/email-channel-messages";
import type { MailControlContext } from "./types";

/** The backend's `RedactionMarkerGuard` refusal: the document was read through a redacted view. */
export function isRedactionRefusal(err: unknown): boolean {
  return isApiError(err) && err.status === 400 && /redaction marker/i.test(err.message);
}

/**
 * The save of a section that has no targeted endpoint (the approval gate, the
 * gate settings): `PUT /channelstore/channels/{id}?version=N`, where `N` is the
 * version the section read — the backend answers 409 when another version is
 * current, as a targeted endpoint does for a stale `expectedVersion`.
 *
 * The body is the STORED document with only the section's own fields changed
 * (`change`), never the page's draft: `emailControl` and the sender lists go
 * back exactly as stored, so the save neither drops the roles nor empties the
 * allowlist. On a 409 the section keeps its edit and the page moves to the
 * current version (or reloads this one); the section re-applies the edit to
 * what it then reads.
 */
export function useIntegrationSectionSave(ctx: MailControlContext) {
  const { t } = useTranslation();
  const mutation = useUpdateChannel();

  const save = async (
    change: (stored: ChannelIntegrationConfiguration) => ChannelIntegrationConfiguration,
  ): Promise<"saved" | "conflict" | "failed"> => {
    const next = change(ctx.config);
    const body: ChannelIntegrationConfiguration = { ...next, platformConfig: withEmailFixedKeys(next.platformConfig) };
    try {
      const result = await mutation.mutateAsync({ id: ctx.integrationId, version: ctx.version, config: body });
      const newVersion = result.location ? parseChannelResourceUri(result.location).version : ctx.version + 1;
      toast.success(t("mailControl.saved", { version: newVersion, defaultValue: "Saved as version {{version}}." }));
      toastChannelWarnings(result.warnings ?? [], t);
      ctx.onChanged(newVersion);
      return "saved";
    } catch (err) {
      if (isApiError(err) && err.status === 409) {
        toast.error(
          t("mailControl.conflict", "Someone changed this integration meanwhile. It was reloaded with your changes kept; check them and apply again."),
        );
        try {
          // The page moves to the current version, or reloads this one when it is
          // still the current one; either way the edit is kept.
          ctx.onChanged(await getChannelCurrentVersion(ctx.integrationId));
        } catch (reloadError) {
          toast.error(getErrorMessage(reloadError));
        }
        return "conflict";
      }
      if (isRedactionRefusal(err)) {
        toast.error(
          t(
            "mailControl.redacted",
            "This integration holds a credential you cannot see, so you cannot save it as a whole. Ask an administrator to apply this change, or to replace the credential with a vault reference.",
          ),
        );
        return "failed";
      }
      toast.error(getErrorMessage(err));
      return "failed";
    }
  };

  return { save, isPending: mutation.isPending };
}
