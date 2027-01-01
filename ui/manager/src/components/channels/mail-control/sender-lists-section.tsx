import { useState } from "react";
import { EmailSenderListsEditor } from "@/components/channels/email-sender-lists";
import { NO_SENDER_EDITS, type SenderEdits } from "@/lib/email-sender-edits";
import type { MailControlContext } from "./types";

/**
 * The sender lists keep their unapplied entries here, so a save of another
 * section (which re-renders the tab at a new version) does not drop them. The
 * tab reports them as a dirty section, and the page's unsaved-changes guard
 * covers leaving with them.
 */
export function SenderListsSection({ ctx }: { ctx: MailControlContext }) {
  const [pending, setPending] = useState<SenderEdits>(NO_SENDER_EDITS);
  return (
    <EmailSenderListsEditor
      integrationId={ctx.integrationId}
      canEdit={ctx.access.canEdit}
      disabled={ctx.disabled}
      versionLoading={ctx.versionLoading}
      onChanged={ctx.onChanged}
      onDirtyChange={ctx.onDirtyChange}
      pending={pending}
      onPendingChange={setPending}
    />
  );
}
