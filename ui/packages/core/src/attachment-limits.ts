/* ──────────────────────────────────────────────
   @eddi/core — what this server lets a user attach

   `GET /conversations/attachment-limits` reports the operator's effective
   limits. A server older than that endpoint answers 404: the defaults below,
   which are the backend's own, then stand in, and `known` stays false.

   One record per page, because a page talks to one server. The host says how it
   is fetched (`loadAttachmentLimits(fetcher)`); everything else reads it.
   ────────────────────────────────────────────── */

export interface AttachmentLimits {
  /** Largest ordinary file, in bytes. */
  maxSizeBytes: number;
  /** Files one message forwards; `Infinity` when the server sets no cap. */
  maxPerTurn: number;
  /** Largest file of a {@link largeMimeTypes} type; 0 when large uploads are off. */
  largeMaxSizeBytes: number;
  /** Types a large file, or one added by link, may have. */
  largeMimeTypes: readonly string[];
  /** Whether a file can be added by link (`POST …/attachments/from-url`). */
  urlUploads: boolean;
  /** Largest request body an endpoint taking files inline (base64 in JSON) accepts; absent where not reported. */
  maxJsonBodyBytes?: number;
  /** False while these are the defaults rather than the server's answer. */
  known: boolean;
}

/** The backend's defaults: `max-size-bytes` 20 MiB, `max-per-turn` 5, large uploads off. */
export const DEFAULT_ATTACHMENT_LIMITS: AttachmentLimits = {
  maxSizeBytes: 20 * 1024 * 1024,
  maxPerTurn: 5,
  largeMaxSizeBytes: 0,
  largeMimeTypes: [],
  urlUploads: false,
  known: false,
};

const size = (value: unknown): number | null =>
  typeof value === "number" && Number.isFinite(value) && value >= 0 ? value : null;

/** Read the endpoint's answer; null when it is not one (a proxy's page, an older shape). */
export function parseAttachmentLimits(raw: unknown): AttachmentLimits | null {
  if (typeof raw !== "object" || raw === null) return null;
  const body = raw as Record<string, unknown>;
  const maxSizeBytes = size(body.maxSizeBytes);
  if (maxSizeBytes === null) return null;
  const perTurn = size(body.maxPerTurn);
  return {
    maxSizeBytes,
    maxPerTurn: perTurn === null ? DEFAULT_ATTACHMENT_LIMITS.maxPerTurn : perTurn === 0 ? Infinity : perTurn,
    largeMaxSizeBytes: size(body.largeMaxSizeBytes) ?? 0,
    largeMimeTypes: Array.isArray(body.largeMimeTypes)
      ? body.largeMimeTypes.filter((m): m is string => typeof m === "string")
      : [],
    urlUploads: body.urlUploads === true,
    ...(size(body.maxJsonBodyBytes) ? { maxJsonBodyBytes: body.maxJsonBodyBytes as number } : {}),
    known: true,
  };
}

/** How long an answer is used before it is asked for again, and after a failure. */
const FRESH_MS = 5 * 60_000;
const RETRY_MS = 60_000;
/** Picks wait for the answer, so a request that never gets one is given up. */
const TIMEOUT_MS = 5_000;

let current = DEFAULT_ATTACHMENT_LIMITS;
let nextLoadAt = 0;
let inFlight: Promise<AttachmentLimits> | null = null;
let generation = 0;
/** The API base URL the answer belongs to, once a host has said. */
let server: string | undefined;
const listeners = new Set<() => void>();

/** The limits as last reported, or the defaults. */
export function currentAttachmentLimits(): AttachmentLimits {
  return current;
}

export function subscribeAttachmentLimits(listener: () => void): () => void {
  listeners.add(listener);
  return () => listeners.delete(listener);
}

/**
 * Ask the server for its limits, at most once every few minutes and once at a
 * time. Never rejects: a server that cannot say keeps what is known already.
 */
export function loadAttachmentLimits(fetcher: () => Promise<unknown>): Promise<AttachmentLimits> {
  if (inFlight) return inFlight;
  if (Date.now() < nextLoadAt) return Promise.resolve(current);
  const mine = generation;
  let routeGone = false;
  let timer: ReturnType<typeof setTimeout> | undefined;
  const answer = fetcher().then(parseAttachmentLimits, (error: unknown) => {
    routeGone = (error as { status?: number } | null)?.status === 404;
    return null;
  });
  const timeout = new Promise<null>((resolve) => (timer = setTimeout(resolve, TIMEOUT_MS, null)));
  // The race drops a late answer, so it cannot overwrite a newer one.
  const load: Promise<AttachmentLimits> = Promise.race([answer, timeout])
    .then((loaded) => {
      clearTimeout(timer);
      // Forgotten meanwhile (another server): a caller still waiting gets that one's answer.
      if (mine !== generation) return loadAttachmentLimits(fetcher);
      inFlight = null;
      nextLoadAt = Date.now() + (loaded ? FRESH_MS : RETRY_MS);
      if (loaded) {
        current = loaded;
        listeners.forEach((listener) => listener());
      } else if (routeGone && current.known) {
        // Rolled back to a server without the route: what it used to allow no longer holds.
        current = DEFAULT_ATTACHMENT_LIMITS;
        listeners.forEach((listener) => listener());
      }
      return current;
    });
  inFlight = load;
  return load;
}

/** Say which API server the page talks to now: another one's answer is forgotten. */
export function attachmentLimitsAreFor(baseUrl: string): void {
  if (server !== undefined && server !== baseUrl) resetAttachmentLimits();
  server = baseUrl;
}

/** Forget what the server said (tests; another server). */
export function resetAttachmentLimits(): void {
  generation += 1;
  current = DEFAULT_ATTACHMENT_LIMITS;
  nextLoadAt = 0;
  inFlight = null;
  listeners.forEach((listener) => listener());
}

/** Why a file cannot be uploaded: too large for any type, or too large for its own. */
export type AttachmentSizeProblem = "too-large" | "type-too-large";

/** A type the browser could not name: the server judges the first bytes. */
const isUnknownType = (type: string) => !type || type === "application/octet-stream";

/** Check a picked file's size before anything is sent; null when it may go up. */
export function attachmentSizeProblem(
  file: { size: number; type: string },
  limits: AttachmentLimits = current,
): AttachmentSizeProblem | null {
  if (file.size <= limits.maxSizeBytes) return null;
  if (file.size > limits.largeMaxSizeBytes) return "too-large";
  const type = (file.type.split(";")[0] ?? "").trim().toLowerCase();
  return isUnknownType(type) || limits.largeMimeTypes.includes(type) ? null : "type-too-large";
}

/** The large-file types in words a user knows: `application/pdf` is "PDF". */
export function largeTypeNames(limits: AttachmentLimits = current): string {
  return limits.largeMimeTypes.map((m) => (m.split("/")[1] ?? m).toUpperCase()).join(", ");
}

/** Whether `text` is a link the server would try: absolute, `http` or `https`. */
export function isAttachableUrl(text: string): boolean {
  try {
    const url = new URL(text.trim());
    return (url.protocol === "https:" || url.protocol === "http:") && url.hostname !== "";
  } catch {
    return false;
  }
}

/** The name to show for a link: the last part of its path, else its host. */
export function fileNameOfUrl(text: string): string {
  try {
    const url = new URL(text.trim());
    const last = url.pathname.split("/").pop();
    if (!last) return url.hostname;
    try {
      return decodeURIComponent(last);
    } catch {
      return last;
    }
  } catch {
    return text.trim();
  }
}
