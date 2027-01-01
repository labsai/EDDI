/* ──────────────────────────────────────────────
   DocumentReadingNote — "Being read · 300 of 1200 pages"

   A large document is stored at once and read in the background; until that is
   done an agent can only say it is still reading. One line under the file's chip
   follows it (`watchDocument`) and stops when the reading has ended.
   ────────────────────────────────────────────── */

import { useEffect, useRef, useState } from "react";
import { Check, Clock, LoaderCircle, TriangleAlert } from "lucide-react";
import { getDocumentStatus, isBeingRead, watchDocument, type DocumentStatus, type ReadingDocument } from "@eddi/core";
import type { ConversationTextKey } from "../i18n/text";
import { useConversationText } from "../react/hooks";

const LABELS: Record<string, ConversationTextKey> = {
  not_started: "conversation.reading.notStarted",
  queued: "conversation.reading.queued",
  running: "conversation.reading.running",
  ready: "conversation.reading.ready",
  partial: "conversation.reading.partial",
  failed: "conversation.reading.failed",
  cancelled: "conversation.reading.cancelled",
  unavailable: "conversation.reading.unavailable",
};

/**
 * The last state seen per document, so a chip that mounts again — staged, then
 * sent; scrolled away and back — does not start over from the upload's answer.
 */
const lastSeen = new Map<string, DocumentStatus>();
const REMEMBERED = 50;

function remember(storageRef: string, status: DocumentStatus) {
  lastSeen.delete(storageRef);
  lastSeen.set(storageRef, status);
  if (lastSeen.size > REMEMBERED) lastSeen.delete(lastSeen.keys().next().value as string);
}

export interface DocumentReadingNoteProps {
  document: ReadingDocument;
  /**
   * The file was sent with a message, so its reading may begin: follow it from
   * "not read yet" too. A file still in the composer starts nothing by waiting.
   */
  sent?: boolean;
  /**
   * What the server answered just now, for a surface that asked instead of taking
   * the upload's state: it wins over what another chip saw last.
   */
  current?: DocumentStatus;
  /** Asks the server; the signed-in apps pass their own client's. */
  read?: (conversationId: string, storageRef: string) => Promise<DocumentStatus>;
  className?: string;
  spinClassName?: string;
}

export function DocumentReadingNote({
  document: doc,
  sent = false,
  current,
  read = getDocumentStatus,
  className,
  spinClassName = "chat-icon-spin",
}: DocumentReadingNoteProps) {
  const t = useConversationText();
  const { conversationId, storageRef } = doc;
  const [status, setStatus] = useState<DocumentStatus>(
    () => current ?? lastSeen.get(storageRef) ?? { state: doc.state, message: doc.message },
  );
  const stateRef = useRef(status.state);
  const readRef = useRef(read);
  useEffect(() => {
    readRef.current = read;
  }, [read]);

  useEffect(() => {
    if (!sent && !isBeingRead(stateRef.current)) return;
    return watchDocument(
      () => readRef.current(conversationId, storageRef),
      (next) => {
        stateRef.current = next.state;
        remember(storageRef, next);
        setStatus(next);
      },
      stateRef.current,
      () => document.visibilityState === "hidden",
    );
  }, [conversationId, storageRef, sent]);

  const label = LABELS[status.state];
  if (!label) return null;
  const Icon = isBeingRead(status.state)
    ? LoaderCircle
    : status.state === "ready"
      ? Check
      : status.state === "not_started"
        ? Clock
        : TriangleAlert;
  const pages = status.state === "running" && status.pagesTotal ? status.pagesTotal : null;
  return (
    // The server's sentence adds the reason of a failure; it is English only.
    <span className={className} title={status.message} data-testid="document-reading" data-state={status.state}>
      <Icon size="1em" aria-hidden="true" className={isBeingRead(status.state) ? spinClassName : undefined} />{" "}
      {/* The state is announced when it changes; the page count is not, or it would talk all the time. */}
      <span role="status">{t(label)}</span>
      {pages !== null && (
        <span aria-hidden="true">
          {" · "}
          {t("conversation.reading.pages", { done: status.pagesDone ?? 0, total: pages })}
        </span>
      )}
    </span>
  );
}
