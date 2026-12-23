/* ──────────────────────────────────────────────
   @eddi/core — where the background reading of a large document stands

   A large PDF is stored first and read in the background afterwards. The upload
   answers with the state at that moment (`processingState`), and
   `GET /conversations/{id}/attachments/{storageRef}/structure` with the state
   now. There is no push outside a turn, so a UI that shows the state asks again.
   ────────────────────────────────────────────── */

/** `DocumentProcessing.Phase`, as its `label()`. */
export type DocumentProcessingState =
  | "not_started"
  | "queued"
  | "running"
  | "ready"
  | "partial"
  | "failed"
  | "cancelled"
  | "unavailable";

/** The part of the structure endpoint's answer that says where reading stands. */
export interface DocumentStatus {
  state: DocumentProcessingState | string;
  /** The same in one English sentence, with the reason of a failure. */
  message?: string;
  pagesDone?: number;
  pagesTotal?: number | null;
}

/** A stored document whose background reading a chip shows. */
export interface ReadingDocument {
  conversationId: string;
  storageRef: string;
  /** Where the reading stood when the file was stored. */
  state: string;
  message?: string;
}

/** The document an upload's answer describes; undefined for an ordinary file. */
export function readingDocument(result: {
  storageRef: string;
  conversationId?: string;
  processingState?: string;
  processingMessage?: string;
}): ReadingDocument | undefined {
  if (!result.processingState || !result.conversationId) return undefined;
  return {
    conversationId: result.conversationId,
    storageRef: result.storageRef,
    state: result.processingState,
    ...(result.processingMessage ? { message: result.processingMessage } : {}),
  };
}

/** Whether the document is waiting to be read, or being read, right now. */
export function isBeingRead(state: string): boolean {
  return state === "queued" || state === "running";
}

/** Whether the state can still change by itself. */
function mayChange(state: string): boolean {
  return isBeingRead(state) || state === "not_started";
}

const FIRST_DELAY_MS = 3_000;
const MAX_DELAY_MS = 15_000;
/** Nothing starts a document nobody asks about: stop asking after a while. */
const NOT_STARTED_GIVE_UP_MS = 10 * 60_000;
const MAX_FAILURES = 4;

/**
 * Follow a document until its reading ends. Asks every 3 s at first and every
 * 15 s later, not at all while the tab is hidden, and gives up after repeated
 * failures or when reading does not start. Returns the function that stops it.
 */
export function watchDocument(
  read: () => Promise<DocumentStatus>,
  onStatus: (status: DocumentStatus) => void,
  initialState: string,
): () => void {
  let stopped = false;
  let timer: ReturnType<typeof setTimeout> | undefined;
  let delay = FIRST_DELAY_MS;
  let failures = 0;
  let state = initialState;
  const since = Date.now();

  const schedule = () => {
    if (stopped || !mayChange(state)) return;
    if (state === "not_started" && Date.now() - since > NOT_STARTED_GIVE_UP_MS) return;
    timer = setTimeout(() => void ask(), delay);
    delay = Math.min(MAX_DELAY_MS, delay * 1.5);
  };
  const ask = async () => {
    if (typeof document !== "undefined" && document.visibilityState === "hidden") {
      schedule();
      return;
    }
    try {
      const status = await read();
      if (stopped) return;
      failures = 0;
      state = status.state;
      onStatus(status);
    } catch {
      failures += 1;
      if (failures >= MAX_FAILURES) return;
    }
    schedule();
  };
  schedule();
  return () => {
    stopped = true;
    clearTimeout(timer);
  };
}
