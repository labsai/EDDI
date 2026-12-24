import { useEffect, useSyncExternalStore } from "react";
import {
  currentAttachmentLimits,
  loadAttachmentLimits,
  subscribeAttachmentLimits,
  type AttachmentLimits,
} from "@eddi/core";
import { fetchAttachmentLimits } from "../lib/api/attachments";

/**
 * What this server lets a user attach: its answer once it has one, the backend's
 * defaults until then and for a server too old to say.
 *
 * @param enabled ask the server; false on a surface that takes no files (yet)
 */
export function useAttachmentLimits(enabled = true): AttachmentLimits {
  useEffect(() => {
    if (enabled) void loadAttachmentLimits(fetchAttachmentLimits);
  }, [enabled]);
  return useSyncExternalStore(subscribeAttachmentLimits, currentAttachmentLimits, currentAttachmentLimits);
}
