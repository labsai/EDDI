/* ──────────────────────────────────────────────
   What went wrong with an attachment, in plain words

   Every chat surface — the widget's Composer, the signed-in apps' composers —
   says the same thing for the same refusal, whatever client it uploads with.
   ────────────────────────────────────────────── */

import { currentAttachmentLimits, largeTypeNames, type AttachmentLimits, type AttachmentSizeProblem } from "@eddi/core";
import type { Translate } from "../i18n/text";

/** A refused upload, as its client's error carries it. */
export interface AttachmentFailure {
  /** HTTP status; 0 when no answer arrived. */
  status: number;
  code?: string | null;
  /** The server's own sentence (English). */
  message?: string | null;
  quota?: string | null;
}

/** "20 MB", "1.5 GB": a limit as a person says it. */
export function describeSize(bytes: number): string {
  const units = ["B", "KB", "MB", "GB", "TB"];
  let value = Math.max(0, bytes);
  let unit = 0;
  while (value >= 1024 && unit < units.length - 1) {
    value /= 1024;
    unit += 1;
  }
  return `${Math.floor(value * 10) / 10} ${units[unit]}`;
}

/** Why a picked file is not even sent. */
export function describeSizeProblem(
  problem: AttachmentSizeProblem,
  file: string,
  t: Translate,
  limits: AttachmentLimits = currentAttachmentLimits(),
): string {
  const max = describeSize(limits.maxSizeBytes);
  if (limits.largeMaxSizeBytes <= limits.maxSizeBytes) return t("conversation.attach.tooLargeMax", { file, max });
  const large = { file, max, largeMax: describeSize(limits.largeMaxSizeBytes), types: largeTypeNames(limits) };
  return problem === "type-too-large"
    ? t("conversation.attach.typeTooLarge", large)
    : t("conversation.attach.tooLargeMaxTypes", large);
}

/** What the server's refusal means for the person who attached `file`. */
export function describeAttachmentFailure(failure: AttachmentFailure, file: string, t: Translate): string {
  const { status, code, message, quota } = failure;
  const limits = currentAttachmentLimits();
  switch (code) {
    case "ATTACHMENT_TOO_LARGE":
      return limits.known ? describeSizeProblem("too-large", file, t, limits) : t("conversation.attach.tooLarge", { file });
    case "ATTACHMENT_TYPE_NOT_ALLOWED":
      return t("conversation.attach.typeNotAllowed", { file, types: largeTypeNames(limits) || "PDF" });
    case "URL_UPLOAD_REFUSED":
      return t("conversation.attach.linkFailed", { file, message: message ?? "" });
    case "URL_UPLOAD_DISABLED":
      return t("conversation.attach.linkDisabled");
    case "URL_UPLOAD_BUSY":
      return status === 429 ? t("conversation.attach.linkBusy") : t("conversation.attach.serverBusy", { file });
    case "CONVERSATION_NOT_FOUND":
      return t("conversation.attach.conversationGone");
    case "ATTACHMENT_UPLOAD_FAILED":
      return status === 503 ? t("conversation.attach.serverBusy", { file }) : t("conversation.attach.failed", { file });
  }
  if (quota === "conversation") return t("conversation.attach.quotaConversation", { file });
  if (quota === "user") return t("conversation.attach.quotaUser", { file });
  // The HTTP layer refuses before the attachment endpoint runs, with no code.
  if (status === 413) return t("conversation.attach.tooLarge", { file });
  if (status === 411) return t("conversation.attach.lengthMissing", { file });
  if (status === 401 || status === 403) return t("conversation.attach.notAllowed");
  if (status === 0) return t("conversation.attach.connectionLost", { file });
  // ATTACHMENT_REJECTED is a catch-all: a declared type the content contradicts,
  // an empty file and, on PostgreSQL, any wrapped SQLException, so an outage can
  // arrive dressed as a rejection. Only the server's own text separates them.
  if (message) return t("conversation.attach.rejectedWhy", { file, message });
  if (status === 429) return t("conversation.attach.tooMany");
  if (status === 502 || status === 503 || status === 504) return t("conversation.attach.serverBusy", { file });
  return code ? t("conversation.attach.rejected", { file }) : t("conversation.attach.failed", { file });
}
