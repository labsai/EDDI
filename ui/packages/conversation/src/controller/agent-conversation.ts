/* ──────────────────────────────────────────────
   AgentConversation — the 1:1 turn state machine

   One conversation with one agent: open it, send turns (streamed or not),
   undo, redo, rerun, stop, cancel a paused turn, restart, and pick the
   conversation back up after a pause resolves. Framework-free: a plain store
   with `subscribe` and `getSnapshot`, read in React through
   `useSyncExternalStore` (`useAgentConversation`), testable without React.

   Moved out of the Chat UI's ChatWidget in phase 3b of the frontend
   unification plan; every guard below is a bug that was once shipped. The
   protocol rules it relies on (six states, ten events, the 409 that restores
   the draft, dropped vs paused turns, `inputField` on `done`) are pinned in
   @eddi/core's README and tests.
   ────────────────────────────────────────────── */

import {
  ApiError,
  buildAttachmentContext,
  extractOutputImages,
  extractOutputTexts,
  findInputField,
  isSkippedTurn,
  isTurnPaused,
  lastStepIndex,
  newIdempotencyKey,
  outputsCarryStepIndexes,
  parseDoneSnapshot,
  parseErrorEvent,
  parseToolCallActivity,
  readingDocument,
  type ReadingDocument,
  stepsToMessages,
  END_REASON_AGENT_VERSION_RETIRED,
  type AttachmentResult,
  type ConversationSnapshot,
  type ConversationState,
  type DoneSnapshot,
  type OutputImage,
  type SSEEvent,
  type ApprovalStatus,
  type InputField,
} from "@eddi/core";
import { englishText, type Translate } from "../i18n/text";
import { skippedTurnMessage, startFailureMessage, turnFailureMessage } from "./notices";
import {
  classifyTurnFailure,
  errorBodyOf,
  isNetworkError,
  isRefusal,
  mappedCode,
  type Reach,
  type TurnFailureClass,
} from "./turn-failure";
import {
  conversationReducer,
  initialConversationState,
  streamingIndex,
  type AgentConversationState,
  type ConversationAction,
  type ConversationMessage,
  type MessageAttachment,
} from "./state";
import type { AgentTransport } from "./transport";

/**
 * How long a submission's Idempotency-Key is reused. The backend remembers a turn
 * for `eddi.turns.idempotency.ttl-seconds` (600 s by default); the client stops a
 * minute short of it, so a key is never reused after the backend may have
 * forgotten the turn — a retry then is a new message with a new key.
 */
export const SUBMISSION_KEY_MAX_AGE_MS = 540_000;

/** What the user's bubble shows for a secret turn. */
export const SECRET_BUBBLE = "●●●●●●●●";

export interface AgentConversationOptions {
  transport: AgentTransport;
  /** The app's translator for the notices the controller writes. English by default. */
  t?: Translate;
  /** Stream turns (the default) or ask for one snapshot per turn. */
  streaming?: boolean;
  /**
   * Whether a turn may be sent at all right now. The Chat UI holds sends until
   * the agent's review notice has had its chance to appear; quick replies and
   * the requested field call `send` directly, so the gate lives here.
   */
  canSend?: () => boolean;
  /** For a start failure's copy: the environment the route named. */
  environment?: string;
  /** A rerun replaced this step's reply: a rating given to the old one no longer applies. */
  onStepRerun?: (stepIndex: number) => void;
  /**
   * After Stop, when to re-read the conversation to learn whether the turn
   * really stopped (milliseconds after the cancel, one read each). `/cancel`
   * stops a running turn only on the pod running it (docs/hitl.md); in a
   * cluster the turn can run on, and its reply and tool effects still count.
   * When a read shows the turn kept going, a notice says so and the reply is
   * shown. Off by default; the apps pass `STOP_VERIFY_DELAYS_MS`.
   */
  stopVerifyDelaysMs?: readonly number[];
  /**
   * When a streamed turn's connection drops after part of the reply arrived,
   * re-read the conversation at these delays (milliseconds, one read each)
   * until the turn settles on the server, showing `reconnecting` meanwhile;
   * the settled reply then replaces the partial one, as a `done` would. Off
   * (the default) or after the last delay, the turn ends as a dropped
   * connection, as before.
   */
  reconnectDelaysMs?: readonly number[];

  /* ─── Host hooks (phase 3c): how a host with its own store and its own copy
     drives the same turn loop. Every one is optional; without them the
     controller behaves as it does for the Chat UI. ─── */

  /**
   * Keep the state in the host's store instead of inside the controller. The
   * Manager keeps its chat in a Zustand store that a dozen components read; the
   * controller reads and writes through this, and `subscribe` delegates to it.
   */
  store?: ConversationStore;
  /**
   * The host's own conversation generation, when something other than
   * `reset()` replaces the conversation on screen (the Manager's agent picker,
   * its history list). A turn whose generation moved on writes nothing more.
   */
  generation?: () => number;
  /**
   * Let a turn whose conversation was replaced keep reading its stream, for at
   * most this long, so the turn the user sent finishes on the server (closing
   * the stream cancels it there). Without it, a replaced conversation's stream
   * stops being read at once. Nothing a detached turn reads is applied.
   */
  detachedGraceMs?: number;
  /**
   * Re-read the conversation after a streamed turn for undo/redo and a state
   * the stream did not report (the default). A host that takes both from the
   * `done` payload (`onTurnSnapshot`) turns it off.
   */
  refreshAfterStream?: boolean;
  /**
   * How a sent message shows its files: as `📎 name` lines in its text (the
   * default) or as `attachments` on the message, which `Message` renders as chips.
   */
  attachmentDisplay?: "text" | "chips";
  /** The texts of one output entry. @eddi/core's `extractOutputTexts` of its `output` list by default. */
  outputTexts?: (output: Record<string, unknown>) => string[];
  /** Every event of the turn on screen, before the controller applies it (a debug panel). */
  onStreamEvent?: (event: SSEEvent) => void;
  /** A turn starts (as the instance property `onTurnStart`, which the Chat UI sets). */
  onTurnStarting?: () => void;
  /** A turn on screen ended, however it ended. */
  onTurnEnd?: () => void;
  /** The snapshot a finished turn answered with: the `done` payload, or the non-streamed reply. */
  onTurnSnapshot?: (snapshot: Partial<ConversationSnapshot>) => void;
  /**
   * Why a turn that finished on the server failed (an ERROR turn's task errors),
   * shown with its reply. Null when it did not fail.
   */
  turnFailure?: (snapshot: Partial<ConversationSnapshot>) => string | null;
  /**
   * Show a refused or failed turn the host's way. Return true when the host
   * presented it (and withdrew the bubble, if it wanted to); the controller then
   * only ends the turn. Return false for the controller's own notices.
   */
  presentFailure?: (failure: TurnFailure, context: TurnFailureContext) => boolean | Promise<boolean>;
}

/** A store the controller keeps its state in, when the host owns it. */
export interface ConversationStore {
  get(): AgentConversationState;
  set(next: AgentConversationState): void;
  subscribe(listener: () => void): () => void;
}

/** A turn that did not end with a reply. */
export interface TurnFailure {
  /**
   * How the controller classified the failure (see `./turn-failure`). Render
   * from this, not from `status`: a 408 and a 413 are both 4xx and mean the
   * opposite about whether the server has the message.
   */
  class: TurnFailureClass;
  /**
   * `refused`: the server turned the turn down before it ran (`class` is
   * `notAccepted`, `ended` or `paused`). `failed`: the request failed (a
   * dropped connection, a 5xx). `streamError`: the stream reported an error
   * while the turn ran.
   */
  kind: "refused" | "failed" | "streamError";
  /** The HTTP status, when the failure was one. */
  status: number | null;
  /** The stream error code, when the backend sent one. */
  code: string | null;
  /** The server's own sentence, or the error's message. */
  message: string;
  /** The error that was thrown, if any. */
  error?: unknown;
  /** Part of the reply had already arrived. */
  partial: boolean;
  /**
   * The stream `error` frame's payload, whole, when it was a JSON object — so a
   * field the backend adds later (an error class, `retryable`) reaches the host
   * without a change here.
   */
  payload?: Record<string, unknown> | null;
  /** Why an ended conversation ended, when the read after a 410 said. */
  endReason?: string | null;
  /** The error body's or the stream frame's `retryable`, when it said. */
  retryable?: boolean | null;
  /** The error body's or the stream frame's `reason` (`turn_not_stored`'s: why it was not saved). */
  reason?: string | null;
  /** The conversation as the read that decided a 409 or a 410 saw it. */
  conversation?: Partial<ConversationSnapshot> | null;
}

export interface TurnFailureContext {
  /** The conversation the turn was sent to. */
  conversationId: string | null;
  /** The id of the turn's user message. */
  userMessageId: string;
  /** What the user sent, unmasked. */
  text: string;
  isSecret: boolean;
  /** The input field the turn answered (cleared when it was sent). */
  answeredField: InputField | null;
  /** Withdraw the turn's bubble and hand its input back to the composer. */
  withdraw(): void;
  /** Whether the conversation the turn belongs to is still on screen. */
  isCurrent(): boolean;
}

/** How `send` ended. `failed` and `refused` carry what happened. */
export type TurnResult =
  | {
      outcome: "sent";
      /**
       * The stream ended without its `done`, and a later read showed the turn
       * settled on the server; its outcome was applied from that read.
       */
      recovered?: boolean;
    }
  | { outcome: "ignored" }
  | { outcome: "refused" | "failed"; failure: TurnFailure };

/** A file sent with a turn: what the context names, and what the bubble shows. */
export interface TurnAttachment {
  storageRef: string;
  fileName: string;
  mimeType?: string;
  sizeBytes?: number;
  forwardableInline?: boolean;
  /** A local preview (an object URL) for an image. */
  previewUrl?: string;
  /** A large document read in the background (`readingDocument(uploadResult)`). */
  reading?: ReadingDocument;
}

/**
 * Per-turn mutable bookkeeping for the SSE loop. `tokensReceived` is what
 * distinguishes a turn the server accepted from one it dropped; `tokenCount`
 * is whether text of the reply is still on screen.
 */
interface TurnContext {
  /**
   * Tokens that reached the reply and are still shown: reset when a
   * `stream_retracted` empties the bubble, so `done` rebuilds the reply.
   */
  tokenCount: number;
  /**
   * Tokens received this turn, never reset: proof the server accepted and ran
   * the turn, even when a `stream_retracted` took all of its text back. Used
   * to decide connection recovery and whether the user's message was consumed.
   */
  tokensReceived: number;
  /**
   * The conversation state as it was when this turn was sent. Required to tell
   * a turn that PAUSED (accepted, then gated) from one the server DROPPED
   * (rejected because the conversation was already paused/busy/ended) — both
   * end with zero tokens and the same conversationState.
   */
  stateBeforeSend: ConversationState | null;
  /** Id of this turn's optimistic user bubble, so a dropped turn can withdraw it. */
  userMessageId: string | null;
  /**
   * This turn's own `done` said AWAITING_HUMAN. A read right after it can still
   * see the previous stored state (READY), because a backend may announce the
   * pause before persisting it; such a read must not take the pause back.
   */
  announcedPause: boolean;
  /**
   * The stream ended with a `done` whose payload could not be parsed. The turn
   * finished on the server, but its outputs, quick replies and state are not
   * known yet: the caller re-reads the conversation and applies that instead.
   */
  doneUnreadable: boolean;
  /** An error the stream reported, kept for the host to present once the stream ends. */
  failure: TurnFailure | null;
  /** A `task_failed` event was seen: the turn may still have recovered, so only `done` decides. */
  taskFailed: boolean;
  /**
   * The turn called a tool or escalated to another model: text streamed before
   * that is replaced by the final answer by design, so a shorter `done` text is
   * no surprise.
   */
  reworked: boolean;
  /**
   * This send repeats a submission an earlier attempt of which may have reached
   * the server and may still be running (that attempt ended as an unknown
   * outcome; same Idempotency-Key), so a "busy" answer means that attempt is
   * still running, not that this message was dropped. A submission whose earlier
   * attempt was only refused (paused, rate limited, 503 ...) does not qualify:
   * the server never accepted it, so a busy answer is an ordinary refusal.
   */
  reusedKey: boolean;
  /** The key this turn carries (its submission's), so its end settles only its own submission. */
  submissionKey: string | null;
  /** This turn's outcome is not settled: its submission keeps its key for a retry. */
  keepSubmission: boolean;
  /**
   * The request went out with its Idempotency-Key. A cross-origin embed that has
   * not opted in sends none, and then no notice may promise that resending is
   * deduplicated.
   */
  keyed: boolean;
  /**
   * The mark of the latest STORED step before this turn (see `latestStepMark`),
   * or null while it is not known. The backend keeps a running say turn in
   * memory only and stores it when it completes, so a read during the turn
   * answers READY with the PREVIOUS step: only a read whose latest step differs
   * from this mark provably contains this turn.
   */
  baseline: string | null;
  /**
   * Settles once the baseline read, issued as the turn is sent, has answered
   * (or failed). It is never early: it went out before the turn could be
   * stored. If it is served late enough to see this turn's own step, the mark
   * matches every later read and nothing is proven, which errs on the safe side.
   */
  baselineRead: Promise<void> | null;
  /**
   * The browser reported no network when this turn was sent. Together with
   * still being offline when it failed, that is the one case in which a failure
   * without any answer establishes that the request never left — a refused
   * preflight, a failed CORS check on the response and a connection dropped
   * after the request went out all reject with the same network error.
   */
  offlineAtSend: boolean;
  /**
   * What this turn sent, unmasked. The pending-turn record is released when the
   * send returns, which a Stop makes it do at once; a turn the server then
   * discards can only be sent again, or handed back, from here.
   */
  input: TurnInput | null;
}

function isOffline(): boolean {
  return typeof navigator !== "undefined" && navigator.onLine === false;
}

/** The raw input of one turn. */
interface TurnInput {
  text: string;
  isSecret: boolean;
  /** Files the host staged itself and passed in with the turn. */
  hostAttachments: readonly TurnAttachment[] | null;
  /** Files that were staged in the controller's composer and cleared when the turn was sent. */
  composerAttachments: AttachmentResult[];
}

/** A turn that was stopped and that the server did not store. */
interface DiscardedTurn {
  userMessageId: string;
  input: TurnInput;
  /** The notice that said so, once it was written. */
  noticeId: string | null;
}

function newTurn(stateBeforeSend: ConversationState | null, userMessageId: string | null = null): TurnContext {
  return {
    tokenCount: 0,
    tokensReceived: 0,
    stateBeforeSend,
    userMessageId,
    announcedPause: false,
    doneUnreadable: false,
    failure: null,
    taskFailed: false,
    reworked: false,
    reusedKey: false,
    submissionKey: null,
    keepSubmission: false,
    keyed: true,
    baseline: null,
    baselineRead: null,
    offlineAtSend: isOffline(),
    input: null,
  };
}

/**
 * A stream that closed, without an error, after part of the reply but before
 * its `done`. The turn is handled as a dropped stream; a host's `presentFailure`
 * can tell this case by the failure's `error`.
 */
export class StreamEndedError extends Error {
  constructor() {
    super("The stream closed before the turn finished");
    this.name = "StreamEndedError";
  }
}

/**
 * What identifies the latest stored step in a read: the step's timestamp and
 * its entries' keys and timestamps. A current-step read carries exactly that
 * step, so two reads with the same mark saw the same stored step. Null when the
 * read carries no step to tell.
 */
export function latestStepMark(snapshot: Partial<ConversationSnapshot> | null | undefined): string | null {
  const steps = snapshot?.conversationSteps;
  if (!Array.isArray(steps) || steps.length === 0) return null;
  const step = steps[steps.length - 1];
  if (!step) return null;
  const entries = Array.isArray(step.conversationStep) ? step.conversationStep : [];
  if (!step.timestamp && entries.length === 0) return null;
  return JSON.stringify([step.timestamp ?? null, entries.map((e) => [e.key, e.timestamp ?? null])]);
}

function uid(prefix: string): string {
  return `${prefix}-${Date.now()}-${Math.random()}`;
}

export function makeAgentMessage(content: string, images?: OutputImage[], stepIndex?: number): ConversationMessage {
  return {
    id: uid("agent"),
    role: "agent",
    content,
    timestamp: Date.now(),
    ...(images?.length ? { images } : {}),
    ...(stepIndex !== undefined ? { stepIndex } : {}),
  };
}

/**
 * Text the client itself wrote — a refused send, a failed undo — as opposed to
 * something the agent said. It renders as a system notice, never as an agent
 * bubble, so a reader cannot take "Undo failed" for the agent speaking.
 */
export function makeNotice(content: string): ConversationMessage {
  return { id: uid("notice"), role: "agent", kind: "notice", content, timestamp: Date.now() };
}

function streamingPlaceholder(): ConversationMessage {
  return { id: uid("agent"), role: "agent", content: "", timestamp: Date.now(), isStreaming: true };
}

/**
 * The `stopVerifyDelaysMs` the apps pass: re-reads for about five minutes.
 * `/cancel` only raises a flag that the pipeline checks between tasks; a model
 * call already streaming does not see it, and the turn settles
 * (EXECUTION_INTERRUPTED over the step before it) only once that call returns.
 * A long reply, the kind people stop, takes far longer than the 6.5 s two reads
 * used to cover, and giving up early took the discarded mark back from a turn
 * the server then discarded.
 */
export const STOP_VERIFY_DELAYS_MS: readonly number[] = [
  1500, 5000, 5000, 10000, 10000, 15000, 15000, 30000, 30000, 30000, 30000, 30000, 30000, 30000, 30000,
];

/** The `reconnectDelaysMs` the apps pass: about half a minute of re-reads. */
export const RECONNECT_DELAYS_MS: readonly number[] = [1000, 2000, 4000, 8000, 15000];

/**
 * How long `followResolvedPause` waits for a resumed turn: re-reads for about
 * five minutes, the ceiling the Manager chat gives a turn it follows.
 */
export const RESOLVED_PAUSE_DELAYS_MS: readonly number[] = [
  1500, 1500, 3000, 3000, 5000, 5000, 10000, 10000, 15000, 15000, 30000, 30000, 30000, 30000, 30000, 30000, 30000,
];

function sleep(ms: number): Promise<void> {
  return new Promise((resolve) => setTimeout(resolve, ms));
}

/** States a stopped turn may be in: it did stop, or the conversation ended. */
const STOPPED_STATES: ReadonlySet<string> = new Set(["EXECUTION_INTERRUPTED", "ENDED"]);

/** An error's HTTP status: @eddi/core's ApiError, or a host client's error that carries one. */
function statusOf(err: unknown): number | null {
  if (err instanceof ApiError) return err.status;
  const status = (err as { status?: unknown } | null)?.status;
  return typeof status === "number" ? status : null;
}

/**
 * A text for comparing a streamed reply with its final one: reasoning blocks
 * (`<think>…</think>`, `<reasoning>…</reasoning>`) and the difference in
 * whitespace and case do not count as a difference.
 */
function comparable(text: string): string {
  return text
    .replace(/<(think|thinking|reasoning)>[\s\S]*?<\/\1>/gi, " ")
    .replace(/\s+/g, " ")
    .trim()
    .toLowerCase();
}

/** The JSON object a frame carries, or null. */
function parseObject(data: string): Record<string, unknown> | null {
  try {
    const parsed: unknown = JSON.parse(data);
    return parsed && typeof parsed === "object" && !Array.isArray(parsed) ? (parsed as Record<string, unknown>) : null;
  } catch {
    return null;
  }
}

function isAbortError(e: unknown): boolean {
  return e instanceof DOMException && e.name === "AbortError";
}

interface PendingTurn {
  text: string;
  /** Files to put back into the composer's staging; files the host passed in stay the host's. */
  attachments: AttachmentResult[];
  isSecret: boolean;
}

function errorMessage(err: unknown): string {
  return err instanceof Error ? err.message : String(err);
}

function toMessageAttachment(a: TurnAttachment): MessageAttachment {
  return {
    storageRef: a.storageRef,
    fileName: a.fileName,
    ...(a.mimeType !== undefined ? { mimeType: a.mimeType } : {}),
    ...(a.sizeBytes !== undefined ? { sizeBytes: a.sizeBytes } : {}),
    ...(a.previewUrl !== undefined ? { previewUrl: a.previewUrl } : {}),
    ...(a.forwardableInline !== undefined ? { forwardableInline: a.forwardableInline } : {}),
    ...(a.reading !== undefined ? { reading: a.reading } : {}),
  };
}

type Listener = () => void;

export class AgentConversation {
  private localState: AgentConversationState;
  private readonly listeners = new Set<Listener>();
  private options: AgentConversationOptions;
  /**
   * Bumped whenever the conversation is switched. Async continuations capture
   * it and bail if it moved, so an abandoned stream cannot write into the
   * conversation that replaced it.
   */
  private generation = 0;
  /** Controller for the in-flight turn, so Stop and New conversation can end it. */
  private abort: AbortController | null = null;
  /**
   * Raw texts sent this session with secret mode on. The backend scrubs a
   * secret turn when it ends and masks older stored turns on read, so after a
   * reload the turn output's `input` and `input:initial` are what mask it
   * (stepsToMessages). This set remains a fallback for a backend that sends
   * neither.
   */
  private readonly secretTexts = new Set<string>();
  /**
   * Raw input of in-flight turns, keyed by the user message's id. A single
   * slot let a late-failing turn withdraw a newer, unrelated message.
   */
  private readonly pendingTurns = new Map<string, PendingTurn>();
  /**
   * Turns sent so far. A turn's late continuations (the re-read after its
   * stream, a Stop's cancel) share the generation with any turn sent after
   * it, so this is what tells them a newer turn now owns the view.
   */
  private turnsSent = 0;
  /** The turn in flight, so Stop can tell its own step from the one before it. */
  private activeTurn: TurnContext | null = null;
  /**
   * Conversations with a turn whose stream is still being drained after the
   * conversation was replaced on screen (`detachedGraceMs`), by count: the
   * turn is still running on the server, and nothing it says is applied.
   */
  private readonly draining = new Map<string, number>();
  /**
   * The stopped turn at the end of the transcript that the server did not
   * store, while it is still there (see `discardedTurn`). The server's "last
   * step" is the turn before it, so retry and undo must not go to the server
   * for it.
   */
  private discarded: DiscardedTurn | null = null;
  /**
   * The discarded turn a send superseded, kept until that send is known to
   * have been accepted: a refused turn is withdrawn, and the stopped turn is
   * the transcript's end, and the conversation's, again.
   */
  private supersededDiscard: { turnId: string; record: DiscardedTurn } | null = null;
  /**
   * The submission whose outcome is not settled, and its `Idempotency-Key`. A
   * key is generated once per user submission and kept while the submission
   * did not end as sent — a refused or failed turn, or one whose outcome is
   * unknown (a 408, a connection that dropped after the send) — so every retry
   * of the same text, files and conversation (the Retry button, the draft sent
   * again, an automatic retry) carries the same key and the backend runs the
   * turn once. Anything else (new text, another conversation, a settled turn)
   * gets a new key.
   */
  private submission: { key: string; signature: string; createdAt: number; mayRun: boolean } | null = null;

  /**
   * An attempt of this turn's submission ended as an unknown outcome: the server
   * may have it and may still be running it. Only then is a later "busy" answer
   * to a resend that first attempt rather than a refusal.
   */
  private markMayRun(turn: TurnContext): void {
    if (this.submission && this.submission.key === turn.submissionKey) this.submission.mayRun = true;
  }

  /**
   * End the submission this turn carried — only if it is still the current one: a
   * later send (started while this one's post-stream read was still running) owns
   * `this.submission` by then, and its retry must find its own key.
   */
  private settle(turn: TurnContext): void {
    if (this.submission && this.submission.key === turn.submissionKey) this.submission = null;
  }

  /** Forget the pending submission: the transcript was reloaded or rewritten, so a repeat is a new message. */
  private forgetSubmission(): void {
    this.submission = null;
  }

  /** The key of the turn is past its age limit (or gone): a notice must not promise it is safe to resend. */
  private keyStale(turn: TurnContext): boolean {
    // No key went out: the backend cannot tell a resend from a new message.
    if (!turn.keyed) return true;
    const s = this.submission;
    return !s || s.key !== turn.submissionKey || Date.now() - s.createdAt >= SUBMISSION_KEY_MAX_AGE_MS;
  }

  constructor(options: AgentConversationOptions, initial: AgentConversationState = initialConversationState) {
    this.options = options;
    this.localState = initial;
  }

  /* ─── Store ─────────────────────────────────── */

  /** The state, from the host's store when it keeps one. */
  private get state(): AgentConversationState {
    return this.options.store ? this.options.store.get() : this.localState;
  }

  subscribe = (listener: Listener): (() => void) => {
    if (this.options.store) return this.options.store.subscribe(listener);
    this.listeners.add(listener);
    return () => {
      this.listeners.delete(listener);
    };
  };

  getSnapshot = (): AgentConversationState => this.state;

  /** Apply one action — the composer's own (attachments, secret mode) come in here too. */
  dispatch = (action: ConversationAction): void => {
    const previous = this.state;
    const next = conversationReducer(previous, action);
    if (next === previous) return;
    if (this.options.store) {
      this.options.store.set(next);
      return;
    }
    this.localState = next;
    for (const listener of [...this.listeners]) listener();
  };

  /** Change options in place: the route, the streaming toggle, the translator. */
  setOptions(options: Partial<AgentConversationOptions>): void {
    this.options = { ...this.options, ...options };
  }

  /**
   * Whether a turn of this conversation is still running from a stream that
   * was detached when the conversation was left (see `detachedGraceMs`). The
   * backend keeps a running say turn in memory only, so a read of the
   * conversation answers READY with the step before it: a host that reopens
   * the conversation asks this to know the turn is not over yet.
   */
  isDraining(conversationId: string): boolean {
    return this.draining.has(conversationId);
  }

  /** Whether a continuation started at `gen` still belongs to the conversation on screen. */
  isCurrent(gen: number): boolean {
    return gen === this.currentGeneration;
  }

  /** The current generation, for a host's own async continuations (a HITL watch). */
  get currentGeneration(): number {
    return this.options.generation ? this.options.generation() : this.generation;
  }

  /** The texts of one output entry (see `outputTexts`). */
  private textsOf(output: unknown): string[] {
    if (!output || typeof output !== "object") return [];
    if (this.options.outputTexts) return this.options.outputTexts(output as Record<string, unknown>);
    return extractOutputTexts((output as { output?: unknown }).output);
  }

  private get t(): Translate {
    return this.options.t ?? englishText;
  }

  private get transport(): AgentTransport {
    return this.options.transport;
  }

  /* ─── Snapshots ─────────────────────────────── */

  /**
   * Apply a conversation read.
   *
   * @param dedupe Suppress texts already rendered from an identical snapshot
   *   slot. ONLY for reads that deliberately revisit a step already shown —
   *   retry and the post-approval refresh. It must stay off for ordinary
   *   sends: `returnCurrentStepOnly=true` pins every response to one output at
   *   index 0, so the key degenerates to the reply text and a repeated
   *   utterance (a fallback, a re-prompt) would be silently swallowed.
   * @param fullHistory The read lists every step (an open or a resume), so
   *   output positions are the server's step indexes.
   */
  applySnapshot(
    snapshot: Partial<ConversationSnapshot>,
    { dedupe = false, fullHistory = false }: { dedupe?: boolean; fullHistory?: boolean } = {},
  ): void {
    const dispatch = this.dispatch;
    // Managed mode never calls start, so without this the client has no
    // conversationId — disabling HITL polling, cancel, retry and attachments
    // for the entire managed route.
    if (snapshot.conversationId) dispatch({ type: "SET_CONVERSATION_ID", id: snapshot.conversationId });
    if (snapshot.conversationState) {
      dispatch({
        type: "SET_CONVERSATION_STATE",
        state: snapshot.conversationState,
        endReason: snapshot.endReason ?? null,
      });
    }

    dispatch({
      type: "SET_UNDO_REDO",
      undoAvailable: snapshot.undoAvailable ?? false,
      redoAvailable: snapshot.redoAvailable ?? false,
    });

    // On a full read the outputs' positions are the server's step indexes —
    // but only when they agree with conversationSteps. When the lists
    // disagree, the transcript is rebuilt from the steps instead (below), which
    // carry the person's turns and the real indexes: output-only agent messages
    // left unstamped would all count as step 0 and key every reply rating to
    // the greeting.
    const outputsList = snapshot.conversationOutputs;
    const useOutputs =
      !!outputsList?.length &&
      (!fullHistory ||
        !snapshot.conversationSteps?.length ||
        outputsCarryStepIndexes(outputsList, snapshot.conversationSteps));
    if (useOutputs && outputsList) {
      outputsList.forEach((output, index, outputs) => {
        const agentReplies: unknown[] = output.output ?? [];
        // inputField items configure the composer rather than the transcript,
        // and only the LATEST turn's request is still open: a full-snapshot
        // refresh (HITL resume) would otherwise re-raise a password prompt from
        // an earlier turn that was already answered.
        if (index === outputs.length - 1) {
          const field = findInputField(agentReplies);
          if (field) dispatch({ type: "SET_INPUT_FIELD", field });
        }
        // Handles bare-string entries too — HITL's pending-approval placeholder
        // and reviewer-rejection message arrive as raw strings.
        for (const text of this.textsOf(output)) {
          // A full read lists every step, so the position is the server's step
          // index (reply ratings are keyed by it). A turn response carries only
          // its own step, at index 0, and is counted instead.
          dispatch({
            type: dedupe ? "ADD_SNAPSHOT_MESSAGE" : "ADD_MESSAGE",
            message: makeAgentMessage(text, undefined, fullHistory ? index : undefined),
          });
        }
        const images = extractOutputImages(agentReplies);
        // Deduplicated by image, not dropped: an image first produced after an
        // approval is new, and is the whole reply when the reply has no text.
        if (images.length) {
          dispatch({
            type: dedupe ? "ADD_SNAPSHOT_MESSAGE" : "ADD_MESSAGE",
            message: makeAgentMessage("", images, fullHistory ? index : undefined),
          });
        }
      });
      // Quick replies from the last output (most recent step) — on a resume
      // too: the buttons the agent offered last are still the open question.
      const lastOutput = outputsList[outputsList.length - 1];
      dispatch({ type: "SET_QUICK_REPLIES", replies: lastOutput?.quickReplies ?? [] });
    }
    // conversationSteps is a FALLBACK, not an additional source. The backend
    // populates BOTH lists from the same memory for every response and only
    // nulls one out when the caller passes returningFields, which this client
    // never sends. Rendering both showed every reply twice — and echoed the
    // user's `input:initial`, which is the raw text even for a secret turn.
    else if (snapshot.conversationSteps?.length) {
      for (const message of stepsToMessages(
        snapshot.conversationSteps,
        this.secretTexts,
        snapshot.conversationOutputs,
        fullHistory,
      )) {
        dispatch({ type: dedupe ? "ADD_SNAPSHOT_MESSAGE" : "ADD_MESSAGE", message });
      }
      // Rebuilt from the steps although outputs exist: the latest output still
      // carries the open input-field request and the quick replies.
      const lastOutput = outputsList?.length ? outputsList[outputsList.length - 1] : null;
      if (lastOutput) {
        const field = findInputField(lastOutput.output ?? []);
        if (field) dispatch({ type: "SET_INPUT_FIELD", field });
        dispatch({ type: "SET_QUICK_REPLIES", replies: lastOutput.quickReplies ?? [] });
      }
    }
  }

  /**
   * Rebuild the view after an undo or redo from the re-read conversation —
   * transcript, undo/redo availability, and what the composer is offering
   * (quick replies, a requested input field). The last two used to be left as
   * the undone turn had set them, so Undo kept showing the buttons of a step
   * that no longer existed.
   */
  private applyHistorySnapshot(
    snapshot: ConversationSnapshot,
    fallback: { undoAvailable: boolean; redoAvailable: boolean },
  ): void {
    const dispatch = this.dispatch;
    // An empty result usually means "could not rebuild", NOT "the conversation
    // is empty" — replacing a populated transcript with [] is how this wiped
    // the whole chat. Only an explicitly empty step list, with no outputs, is
    // empty.
    const msgs = stepsToMessages(snapshot.conversationSteps, this.secretTexts, snapshot.conversationOutputs, true);
    if (msgs.length) {
      dispatch({ type: "REPLACE_MESSAGES", messages: msgs });
    } else if (
      Array.isArray(snapshot.conversationSteps) &&
      snapshot.conversationSteps.length === 0 &&
      !snapshot.conversationOutputs?.length
    ) {
      dispatch({ type: "REPLACE_MESSAGES", messages: [] });
    }
    // The state of the step now on top — the one the next send is judged
    // against (isSkippedTurn): undoing an ERROR turn back to a READY step must
    // not keep describing the error, and an undo past a pause that was resolved
    // meanwhile must not leave AWAITING_HUMAN behind.
    if (snapshot.conversationState) {
      dispatch({
        type: "SET_CONVERSATION_STATE",
        state: snapshot.conversationState,
        endReason: snapshot.endReason ?? null,
      });
    }
    dispatch({
      type: "SET_UNDO_REDO",
      undoAvailable: snapshot.undoAvailable ?? fallback.undoAvailable,
      redoAvailable: snapshot.redoAvailable ?? fallback.redoAvailable,
    });
    const outputs = snapshot.conversationOutputs;
    const last = outputs?.length ? outputs[outputs.length - 1] : undefined;
    dispatch({ type: "SET_QUICK_REPLIES", replies: last?.quickReplies ?? [] });
    const field = findInputField(last?.output);
    if (field) dispatch({ type: "SET_INPUT_FIELD", field });
    else dispatch({ type: "CLEAR_INPUT_FIELD" });
  }

  /* ─── Finishing a turn ──────────────────────── */

  /** Withdraw a refused turn's bubble and hand its text (and files) back to the composer. */
  private withdraw(turnId: string | null): void {
    if (!turnId) {
      this.dispatch({ type: "REMOVE_EMPTY_STREAMING_MESSAGE" });
      return;
    }
    const pending = this.pendingTurns.get(turnId);
    this.pendingTurns.delete(turnId);
    this.dispatch({
      type: "WITHDRAW_LAST_USER_MESSAGE",
      messageId: turnId,
      draft: pending?.text,
      attachments: pending?.attachments,
      wasSecret: pending?.isSecret,
    });
    // The refused turn was never stored: a stopped turn it followed is the end
    // of the transcript again, and still no step.
    const superseded = this.supersededDiscard;
    if (superseded?.turnId === turnId) {
      this.supersededDiscard = null;
      if (!this.discarded) this.discarded = superseded.record;
    }
  }

  /**
   * Apply a finished turn: the `done` payload, or — when that was unreadable —
   * the conversation re-read after the stream, which carries the same fields.
   */
  private applyDone(snapshot: DoneSnapshot | null, turn: TurnContext): void {
    const dispatch = this.dispatch;
    const outputs = snapshot?.conversationOutputs;
    const lastOutput = outputs?.length ? outputs[outputs.length - 1] : undefined;
    const outputText = this.textsOf(lastOutput).join("\n\n");
    const outputImages = extractOutputImages(lastOutput?.output);
    const skipped = isSkippedTurn(snapshot, turn.tokensReceived, turn.stateBeforeSend);
    // Why the turn failed on the server, shown with whatever it said (a host's
    // copy; the Chat UI has none). Never for a skipped turn: its payload is the
    // previous step's.
    const failure = skipped || !snapshot ? null : (this.options.turnFailure?.(snapshot) ?? null);
    const failureLine = failure ? `⚠️ ${failure}` : "";
    if (snapshot && !skipped) this.options.onTurnSnapshot?.(snapshot);

    // A requested input field (a password prompt) arrives here on the streaming
    // path, which is the default. Reading it only from the non-streaming
    // snapshot meant the key went into the plain textarea, was shown in clear
    // and was sent without `secretInput`. A skipped turn carries the PREVIOUS
    // step's outputs, so it must not re-apply.
    const inputField = skipped ? null : findInputField(lastOutput?.output);
    if (inputField) dispatch({ type: "SET_INPUT_FIELD", field: inputField });

    if (skipped && turn.reusedKey && snapshot?.conversationState === "IN_PROGRESS") {
      // A retry of a submission that may still be running (same Idempotency-Key):
      // "busy" here means the first attempt is still working, not that this
      // message was dropped. Keep it; the user is told to look again.
      turn.keepSubmission = true;
      dispatch({ type: "REMOVE_EMPTY_STREAMING_MESSAGE" });
      dispatch({
        type: "ADD_MESSAGE",
        message: makeNotice(turnFailureMessage("unknownOutcome", null, this.t, { stale: this.keyStale(turn) })),
      });
    } else if (skipped) {
      // The server dropped this turn without consuming it. The payload carries
      // the PREVIOUS step's outputs, so its quick replies must not be applied.
      // The user's own bubble goes too: leaving it asserts the message was
      // sent when it never reached the agent; withdrawing it hands the text
      // back to the composer.
      this.withdraw(turn.userMessageId);
      dispatch({ type: "ADD_MESSAGE", message: makeNotice(skippedTurnMessage(snapshot?.conversationState, this.t)) });
    } else if (turn.tokenCount === 0) {
      // No tokens, but the turn WAS accepted. Any text lives only in the done
      // payload — including HITL's pending-approval placeholder, which arrives
      // as a bare string. Dropping it left a paused turn rendering "No response".
      // A blocked or rewritten answer often arrives with no token at all: the
      // guardrail notice that explains it rides on the placeholder, and must
      // survive the placeholder's replacement.
      const placeholder = this.state.messages.find((m) => m.role === "agent" && m.isStreaming && m.content === "");
      const guardrails = placeholder?.guardrails;
      dispatch({ type: "REMOVE_EMPTY_STREAMING_MESSAGE" });
      // A failed turn's reason goes into its reply rather than beside it, so
      // it does not leave an empty bubble above its explanation.
      const content = [outputText, failureLine].filter(Boolean).join("\n\n");
      if (content || outputImages.length) {
        dispatch({
          type: "ADD_MESSAGE",
          message: { ...makeAgentMessage(content, outputImages), ...(guardrails ? { guardrails } : {}) },
        });
      } else if (
        snapshot &&
        !inputField &&
        // Quick replies, buttons, links, an input field: anything the output holds
        // is a reply even when it has no text.
        !(lastOutput && ((lastOutput.output?.length ?? 0) > 0 || (lastOutput.quickReplies?.length ?? 0) > 0)) &&
        !isTurnPaused(snapshot, turn.stateBeforeSend) &&
        snapshot.conversationState !== "ENDED"
      ) {
        // The turn finished and nothing came of it. A bubble that just goes
        // away leaves a question with no reply and no notice.
        const failedTurn =
          turn.taskFailed || snapshot.conversationState === "ERROR" || snapshot.conversationState === "EXECUTION_INTERRUPTED";
        dispatch({
          type: "ADD_MESSAGE",
          message: makeNotice(turnFailureMessage(failedTurn ? "failed" : "empty", null, this.t)),
        });
      }
      if (!isTurnPaused(snapshot, turn.stateBeforeSend)) {
        dispatch({ type: "SET_QUICK_REPLIES", replies: lastOutput?.quickReplies ?? [] });
      }
    } else if (outputs?.length) {
      // Tokens already rendered the answer, but responseValidation can
      // SUPERSEDE them (fallback text) after the fact. The snapshot is
      // authoritative.
      const streamed = this.state.messages.find((m) => m.role === "agent" && m.isStreaming && m.kind !== "notice");
      const revised =
        !turn.reworked &&
        !!outputText &&
        !!streamed &&
        !streamed.guardrails?.length &&
        outputText.trim() !== streamed.content.trim() &&
        outputText.trim().length < streamed.content.trim().length &&
        // Interim commentary before the final round ("Let me look that up… <answer>")
        // is the designed case of a tool-enabled turn, not a surprise. Neither is a
        // final text that is the streamed one with its reasoning blocks or
        // whitespace stripped.
        !comparable(streamed.content).includes(comparable(outputText));
      if (outputText) dispatch({ type: "RECONCILE_LAST_AGENT", content: outputText });
      // The final text is SHORTER than what streamed: it replaced the text on
      // screen, which the reader would otherwise take for a glitch.
      if (revised) dispatch({ type: "ADD_MESSAGE", message: makeNotice(this.t("conversation.reply.revised")) });
      // After the reconcile, which would take an appended reason with it.
      if (failureLine) dispatch({ type: "APPEND_TO_LAST_AGENT", token: `\n\n${failureLine}` });
      // Images never stream as tokens; the snapshot is their only source.
      if (outputImages.length) dispatch({ type: "ADD_MESSAGE", message: makeAgentMessage("", outputImages) });
      dispatch({ type: "SET_QUICK_REPLIES", replies: lastOutput?.quickReplies ?? [] });
    }

    if (snapshot?.conversationState) {
      // Remembered for the post-stream re-read, which may still see READY.
      if (snapshot.conversationState === "AWAITING_HUMAN") turn.announcedPause = true;
      dispatch({ type: "SET_CONVERSATION_STATE", state: snapshot.conversationState });
    }

    dispatch({ type: "FINISH_STREAMING" });
    dispatch({ type: "SET_PROCESSING", value: false });
  }

  /**
   * Apply one stream event. Returns `true` when the stream is logically
   * complete (done / error), so the caller can stop reading.
   */
  private handleEvent(event: SSEEvent, turn: TurnContext): boolean {
    const dispatch = this.dispatch;
    switch (event.type) {
      case "token":
        turn.tokenCount += 1;
        turn.tokensReceived += 1;
        dispatch({ type: "SET_THINKING", value: false });
        // Text is flowing, so whichever model won the cascade is answering.
        dispatch({ type: "SET_ESCALATING", value: false });
        // Resumed output also means the tool finished (a server before 6.7
        // sends no tool_result).
        dispatch({ type: "SET_ACTIVE_TOOL", tool: null });
        dispatch({ type: "APPEND_TO_LAST_AGENT", token: event.data });
        return false;

      // Pipeline progress. The backend emits no "thinking" event, so these are
      // what actually tell us the agent is working before any text.
      case "task_start":
        if (turn.tokenCount === 0) dispatch({ type: "SET_THINKING", value: true });
        return false;

      case "task_complete":
        return false;

      case "task_failed":
        // The turn may still recover (cascade escalation, retry), so done/error
        // decides the outcome — but stop implying the agent is composing, and
        // remember it: a turn that then ends with nothing says why.
        turn.taskFailed = true;
        dispatch({ type: "SET_THINKING", value: false });
        dispatch({ type: "SET_ACTIVE_TOOL", tool: null });
        return false;

      // Emitted right before each tool runs — the name only. Deliberately NOT
      // guarded on tokenCount: a model may write a sentence and then call a
      // tool, and the silence while that tool runs is the wait worth
      // explaining. The next token clears it.
      case "tool_call": {
        const tool = parseToolCallActivity(event.data);
        turn.reworked = true;
        if (tool) dispatch({ type: "SET_ACTIVE_TOOL", tool });
        return false;
      }

      // EDDI 6.7: `{tool, callId, status, durationMs}` once per call, right
      // after it ran (never its arguments or result). Calls run one after
      // another, so the call on screen is finished: back to "Thinking…"
      // rather than naming a tool that is no longer running.
      case "tool_result":
        dispatch({ type: "SET_ACTIVE_TOOL", tool: null });
        if (turn.tokenCount === 0) dispatch({ type: "SET_THINKING", value: true });
        return false;

      // EDDI 6.7: `{reason, taskId, chars}` — the text one LLM task streamed for
      // this reply is no longer its answer (re-ask, guardrail rewrite or block,
      // fallback). Remove those `chars` UTF-16 code units from the bubble's end
      // (all of it when absent): an earlier task's text stays. The replacement
      // arrives as tokens, and `done` stays authoritative. A bubble left empty
      // counts as token-less again, so `done` rebuilds it if no token follows.
      case "stream_retracted": {
        dispatch({ type: "CLEAR_LAST_AGENT_TEXT", chars: parseRetractedChars(event.data) });
        // The bubble the reducer trimmed. Still holding an earlier task's text, the
        // reply is not waiting: only an emptied one is token-less and "thinking".
        const messages = this.state.messages;
        const idx = streamingIndex(messages);
        if (idx === -1 || messages[idx]?.content === "") {
          turn.tokenCount = 0;
          dispatch({ type: "SET_THINKING", value: true });
        }
        return false;
      }

      // Step starts are pure observability — task_start already raised the
      // thinking indicator, guarded on tokenCount so it cannot come back after
      // text has begun.
      case "cascade_step_start":
        return false;

      // A cheaper model was abandoned mid-turn. The wait that follows is
      // silent — a buffered cascade emits its whole answer as one token — so
      // say something rather than leave a bare spinner.
      case "cascade_escalation":
        turn.reworked = true;
        dispatch({ type: "SET_ESCALATING", value: true });
        return false;

      // Why the reply's text is what it is (a block message, a rewrite). The
      // payload is `{type, phase, action, taskId}` and never the screened text.
      case "guardrail_triggered": {
        try {
          const parsed = JSON.parse(event.data) as Record<string, unknown>;
          if (typeof parsed.type === "string" && parsed.type) {
            dispatch({
              type: "ADD_GUARDRAIL",
              notice: {
                type: parsed.type,
                phase: typeof parsed.phase === "string" ? parsed.phase : "",
                action: typeof parsed.action === "string" ? parsed.action : "",
              },
            });
          }
        } catch {
          // Malformed payload — nothing to show.
        }
        return false;
      }

      case "done": {
        const snapshot = parseDoneSnapshot(event.data);
        if (!snapshot) {
          // The turn finished on the server, but its payload is unreadable (a
          // proxy truncated it, say). Stop reading; the caller re-reads the
          // conversation and applies that instead.
          turn.doneUnreadable = true;
          return true;
        }
        this.applyDone(snapshot, turn);
        return true;
      }

      case "error": {
        // Payload is {"message":"…","code":"…"}, not a bare string.
        const { message, code } = parseErrorEvent(event.data);
        // A frame without a code is a failure while the turn ran; a code is
        // classified by `turn-failure` (the one place new codes are mapped).
        const frame = parseObject(event.data);
        const reason = typeof frame?.reason === "string" ? frame.reason : null;
        const retryable = typeof frame?.retryable === "boolean" ? frame.retryable : null;
        const cls: TurnFailureClass =
          code === null ? "failed" : classifyTurnFailure({ status: null, code, partial: turn.tokensReceived > 0, reason });
        const unconsumed = turn.tokensReceived === 0 && isRefusal(cls);
        if (this.options.presentFailure) {
          // The host shows it, once the stream has ended (it may want a read).
          turn.failure = {
            class: cls,
            kind: unconsumed ? "refused" : "streamError",
            status: null,
            code,
            message,
            partial: turn.tokensReceived > 0,
            payload: frame,
            retryable,
            reason,
          };
          return true;
        }
        this.presentDefaultStreamError(turn, unconsumed, cls, code, message, retryable, reason);
        return true;
      }

      default:
        // Unknown event: ignore rather than render. New backend events must
        // never leak into the transcript as visible text.
        return false;
    }
  }

  /* ─── Open ──────────────────────────────────── */

  /**
   * Open a conversation: the one the route names on first load, a fresh one on
   * restart. Every await re-checks the generation: "New conversation" clicked
   * while a welcome read was in flight used to get the OLD conversation's
   * greeting grafted onto the new one.
   */
  async open(fresh: boolean): Promise<void> {
    this.forgetSubmission();
    const gen = this.currentGeneration;
    const dispatch = this.dispatch;
    const transport = this.transport;
    dispatch({ type: "SET_START_FAILED", value: false });
    try {
      if (transport.mode === "local" && transport.welcome) {
        const result = await transport.welcome();
        if (!this.isCurrent(gen)) return;
        dispatch({ type: "SET_CONVERSATION_ID", id: result.conversationId });
        dispatch({ type: "ADD_MESSAGE", message: result.message });
        dispatch({ type: "SET_QUICK_REPLIES", replies: result.quickReplies });
        dispatch({ type: "SET_CONVERSATION_STATE", state: "READY" });
      } else if (transport.mode === "managed" && transport.openManaged) {
        const snapshot = await transport.openManaged(fresh);
        if (!this.isCurrent(gen)) return;
        // The route names an intent; the snapshot names the agent, whose review
        // notice must be shown like any other's.
        dispatch({ type: "SET_OPENED_AGENT", agentId: snapshot.agentId || null });
        this.applySnapshot(snapshot, { fullHistory: true });
        this.onOpened?.(snapshot, gen);
      } else if (transport.mode === "conversation" && transport.start) {
        const conversationId = await transport.start();
        if (!this.isCurrent(gen)) return;
        dispatch({ type: "SET_CONVERSATION_ID", id: conversationId });
        // Pick up the welcome message.
        const snapshot = await transport.read(conversationId);
        if (!this.isCurrent(gen)) return;
        this.applySnapshot(snapshot, { fullHistory: true });
        this.onOpened?.(snapshot, gen);
      }
    } catch (err) {
      if (!this.isCurrent(gen)) return;
      // A managed conversation that did not load names no agent; waiting on its
      // notice would keep the input closed for good.
      if (transport.mode === "managed" && this.state.openedAgentId === undefined) {
        dispatch({ type: "SET_OPENED_AGENT", agentId: null });
      }
      console.error("Failed to start conversation:", err);
      // A failed start used to reach the console only, leaving the client on
      // "Starting conversation…" for good.
      dispatch({ type: "ADD_MESSAGE", message: makeNotice(startFailureMessage(err, this.t, this.options.environment)) });
      // The composer is closed until a conversation exists; this is the way out.
      dispatch({ type: "SET_START_FAILED", value: true });
    }
  }

  /**
   * Called with the snapshot an open read, for what the host shows from it
   * (the agent's name). Not called for a stale open.
   */
  onOpened?: (snapshot: Partial<ConversationSnapshot>, generation: number) => void;

  /**
   * Resume an existing conversation by id: install its full history — the
   * transcript, undo/redo, the open input-field request, the pause, AND the
   * quick replies the last reply offered, which a resumed conversation used to
   * lose (the Manager showed none until the next turn).
   */
  async resume(conversationId: string): Promise<boolean> {
    // The transcript is replaced by what the server has: a pending submission
    // either completed (its answer is in it) or is a different message now.
    this.forgetSubmission();
    // A resume switches conversations, so it takes a generation of its own
    // BEFORE it awaits: a slower earlier resume must not land over a newer
    // one, and a turn still streaming must not write into the resumed
    // transcript. The transcript itself is only replaced once the read
    // succeeds, so a failed resume leaves what was on screen. (A host that
    // keeps its own generation bumps it itself; this one is then unread.)
    this.abort?.abort();
    this.abort = null;
    this.generation += 1;
    const gen = this.currentGeneration;
    if (this.state.isProcessing) {
      // Whatever was running belongs to the generation just left, and its
      // continuations will not lower these any more.
      this.dispatch({ type: "REMOVE_EMPTY_STREAMING_MESSAGE" });
      this.dispatch({ type: "FINISH_STREAMING" });
    }
    try {
      const snapshot = await this.transport.read(conversationId);
      if (!this.isCurrent(gen)) return false;
      this.dispatch({ type: "CLEAR_MESSAGES" });
      this.dispatch({ type: "SET_CONVERSATION_ID", id: conversationId });
      this.applySnapshot(snapshot, { fullHistory: true });
      return true;
    } catch (err) {
      if (!this.isCurrent(gen)) return false;
      console.error("Failed to resume conversation:", err);
      return false;
    }
  }

  /* ─── Send ──────────────────────────────────── */

  /**
   * Send a turn. Quick replies and the requested field call this directly.
   *
   * @param extras.attachments Files the host staged itself (the Manager's
   *   composer), sent instead of the controller's `pendingAttachments`.
   * @returns How the turn ended. The Chat UI ignores it; the Manager's mutation
   *   rejects on `refused` and `failed`.
   */
  async send(text: string, isSecret?: boolean, extras: { attachments?: readonly TurnAttachment[] } = {}): Promise<TurnResult> {
    const dispatch = this.dispatch;
    const t = this.t;
    const transport = this.transport;
    // Re-entrancy guard. Quick replies and the requested field bypass the
    // composer's disabled state, so a click during an in-flight turn used to
    // start a second one — two streams writing into the same transcript.
    if (this.state.isProcessing) return { outcome: "ignored" };
    // Nothing is sent before the host says it may be (the review notice).
    if (this.options.canSend && !this.options.canSend()) return { outcome: "ignored" };

    // Conversation identity for THIS turn. Every async continuation below must
    // re-check it: New Conversation can land while a request is in flight.
    const sendGen = this.currentGeneration;
    this.turnsSent += 1;
    const turnNumber = this.turnsSent;
    // A discarded turn above this one is history on screen only: "the last
    // step" is now this turn's. Held until the turn is known not to have been
    // refused (`withdraw` puts it back).
    const supersededRecord = this.discarded;
    this.discarded = null;
    this.supersededDiscard = null;
    const conversationId = this.state.conversationId;
    const answeredField = this.state.activeInputField;

    // Attachments staged in the composer travel with THIS turn as attachment_N
    // context entries — the only path the backend reads. A secret turn never
    // forwards a file: a masked turn must not leak one to the model (the
    // composers block the combination; a field the agent asked for can still
    // bring it about). The staged files stay staged.
    const fromHost = extras.attachments !== undefined;
    const staged: readonly TurnAttachment[] = isSecret ? [] : (extras.attachments ?? this.state.pendingAttachments.map((a) => ({ ...a, reading: readingDocument(a) })));
    const attachmentContext = buildAttachmentContext(staged);
    const secretContext = isSecret ? { secretInput: { type: "string" as const, value: "true" } } : undefined;
    const context =
      secretContext || Object.keys(attachmentContext).length > 0
        ? { ...secretContext, ...attachmentContext }
        : undefined;

    // One key per submission, the same on every retry of it (see `submission`).
    const signature = JSON.stringify([conversationId, text, !!isSecret, staged.map((a) => a.storageRef)]);
    // A kept key is reused only for the same message in the same conversation and
    // only while the backend still remembers the turn (SUBMISSION_KEY_MAX_AGE_MS).
    if (this.submission && Date.now() - this.submission.createdAt >= SUBMISSION_KEY_MAX_AGE_MS) this.submission = null;
    const reusedKey = this.submission?.signature === signature;
    if (!reusedKey) this.submission = { key: newIdempotencyKey(), signature, createdAt: Date.now(), mayRun: false };
    const idempotencyKey = this.submission!.key;

    // Attachments are named in the transcript so the user can see what was
    // actually sent: as chips on the message, or as text lines. A file above
    // the forward limit was stored but will not be inlined; the model gets a
    // note in its place, so the agent may or may not reach the content — say
    // the part we know is true. The text line does not survive an undo/redo.
    // A large document is a chip either way: its reading goes on after the
    // message is sent, and only a chip can follow it.
    const chips = this.options.attachmentDisplay === "chips";
    const asChips = chips ? staged : staged.filter((a) => a.reading);
    const asLines = chips ? [] : staged.filter((a) => !a.reading);
    const attachmentLine =
      asLines.length
        ? asLines
            .map((a) =>
              a.forwardableInline === false ? t("conversation.attach.largeLine", { file: a.fileName }) : `📎 ${a.fileName}`,
            )
            .join("\n")
        : "";
    const displayed = isSecret ? SECRET_BUBBLE : text;
    const userMsg: ConversationMessage = {
      id: uid("user"),
      role: "user",
      content: [attachmentLine, displayed].filter(Boolean).join("\n\n"),
      timestamp: Date.now(),
      ...(asChips.length ? { attachments: asChips.map(toMessageAttachment) } : {}),
    };
    // Remember the REAL input per turn: the bubble content is display text
    // (masked secrets, "📎 name" lines) and must never be what we hand back.
    const turnId = userMsg.id;
    if (supersededRecord) this.supersededDiscard = { turnId, record: supersededRecord };
    this.pendingTurns.set(turnId, {
      text,
      attachments: fromHost || isSecret ? [] : this.state.pendingAttachments,
      isSecret: !!isSecret,
    });
    if (isSecret && text.trim()) this.secretTexts.add(text.trim());

    dispatch({ type: "ADD_MESSAGE", message: userMsg });
    if (!fromHost && !isSecret) dispatch({ type: "CLEAR_ATTACHMENTS" });
    // A requested input field lasts for ONE reply. A quick reply answers it too.
    dispatch({ type: "CLEAR_INPUT_FIELD" });
    dispatch({ type: "SET_QUICK_REPLIES", replies: [] });
    dispatch({ type: "SET_PROCESSING", value: true });
    dispatch({ type: "SET_THINKING", value: true });
    // Start every turn un-escalated and tool-less, however the previous one ended.
    dispatch({ type: "SET_ESCALATING", value: false });
    dispatch({ type: "SET_ACTIVE_TOOL", tool: null });

    // This turn's controller. Every transport honours it, so Stop and New
    // conversation actually stop a turn instead of only hiding it.
    const abort = new AbortController();
    this.abort = abort;
    /** True once Stop or New conversation has taken this turn over. */
    const stopped = () => this.abort !== abort;
    const turn = newTurn(this.state.conversationState, turnId);
    turn.reusedKey = reusedKey && !!this.submission?.mayRun;
    turn.submissionKey = idempotencyKey;
    turn.keyed = transport.sendsIdempotencyKeys?.() ?? true;
    turn.input = {
      text,
      isSecret: !!isSecret,
      hostAttachments: fromHost ? staged : null,
      composerAttachments: fromHost || isSecret ? [] : this.pendingTurns.get(turnId)?.attachments ?? [],
    };
    this.activeTurn = turn;
    if (conversationId && transport.mode !== "local") this.readBaseline(conversationId, turn);
    const failureContext: TurnFailureContext = {
      conversationId,
      userMessageId: turnId,
      text,
      isSecret: !!isSecret,
      answeredField,
      withdraw: () => this.withdraw(turnId),
      isCurrent: () => this.isCurrent(sendGen),
    };
    this.onTurnStart?.();
    this.options.onTurnStarting?.();
    let result: TurnResult = { outcome: "sent" };

    try {
      if (transport.mode === "local" && transport.stream) {
        dispatch({ type: "ADD_MESSAGE", message: streamingPlaceholder() });
        const localTurn = newTurn(this.state.conversationState);
        let localDone = false;
        for await (const event of transport.stream(null, text, { signal: abort.signal })) {
          // Stopped, or a new conversation: its events (and the quick replies
          // below) belong to a turn nobody is showing any more.
          if (!this.isCurrent(sendGen) || stopped()) return result;
          if (this.handleEvent(event, localTurn)) localDone = true;
        }
        if (!this.isCurrent(sendGen) || stopped()) return result;
        if (localTurn.doneUnreadable) this.applyDone(null, localTurn);
        // Safety net: finish streaming if the stream closed without a done event.
        if (!localDone) dispatch({ type: "FINISH_STREAMING" });
        dispatch({ type: "SET_QUICK_REPLIES", replies: transport.quickRepliesAfter?.(text) ?? [] });
      } else if (transport.mode === "managed" && transport.say) {
        const snapshot = await transport.say(null, text, { context, signal: abort.signal, idempotencyKey });
        // Stopped, or the conversation was replaced, while the reply was in
        // flight: it belongs to a turn nobody is waiting for any more.
        if (!this.isCurrent(sendGen) || stopped()) return result;
        dispatch({ type: "SET_THINKING", value: false });
        this.applyTurnSnapshot(snapshot, turn.stateBeforeSend);
        dispatch({ type: "SET_PROCESSING", value: false });
      } else if (this.options.streaming !== false && transport.stream && conversationId) {
        dispatch({ type: "ADD_MESSAGE", message: streamingPlaceholder() });
        result = await this.readStream(
          transport,
          conversationId,
          text,
          { context, idempotencyKey },
          abort,
          turn,
          sendGen,
          turnNumber,
          failureContext,
        );
      } else if (transport.say && conversationId) {
        const snapshot = await transport.say(conversationId, text, { context, signal: abort.signal, idempotencyKey });
        if (!this.isCurrent(sendGen) || stopped()) return result;
        dispatch({ type: "SET_THINKING", value: false });
        this.applyTurnSnapshot(snapshot, turn.stateBeforeSend);
        dispatch({ type: "SET_PROCESSING", value: false });
      }
    } catch (err) {
      result = await this.handleSendFailure(err, { sendGen, turn, turnId, conversationId, stopped, failureContext });
    } finally {
      // A settled turn ends its submission; an unsettled one keeps its key for the retry.
      if (!turn.keepSubmission && result.outcome === "sent") this.settle(turn);
      this.pendingTurns.delete(turnId);
      if (this.abort === abort) this.abort = null;
      if (this.activeTurn === turn) this.activeTurn = null;
      if (this.isCurrent(sendGen)) this.options.onTurnEnd?.();
    }
    return result;
  }

  /**
   * Read the latest stored step as the turn is sent, so a later read can tell
   * whether it holds THIS turn (see `TurnContext.baseline`). Only when a check
   * needs it: following a dropped stream, or verifying Stop. Not awaited — the
   * send does not wait on it.
   */
  private readBaseline(conversationId: string, turn: TurnContext): void {
    if (!this.options.reconnectDelaysMs?.length && !this.options.stopVerifyDelaysMs?.length) return;
    turn.baselineRead = this.transport.read(conversationId, true).then(
      (snapshot) => {
        turn.baseline = latestStepMark(snapshot);
      },
      () => {
        // Unknown: no later read can prove the turn settled, so none is trusted.
      },
    );
  }

  /** Apply a turn answered by one snapshot: its reply, then why it failed, if it did. */
  private applyTurnSnapshot(snapshot: Partial<ConversationSnapshot>, stateBeforeSend: ConversationState | null): void {
    const messagesBefore = this.state.messages.length;
    this.applySnapshot(snapshot);
    this.options.onTurnSnapshot?.(snapshot);
    const failure = this.options.turnFailure?.(snapshot);
    if (failure) {
      this.dispatch({ type: "ADD_MESSAGE", message: makeAgentMessage(`⚠️ ${failure}`) });
      return;
    }
    // The turn finished and nothing came of it — the check `applyDone` makes for
    // a streamed turn. Anything the reply rendered (a text, an image, quick
    // replies, a requested field) is an answer; a pause or an end has its own.
    const state = snapshot.conversationState;
    const finished = state === "READY" || state === "ERROR" || state === "EXECUTION_INTERRUPTED";
    const lastOutput = snapshot.conversationOutputs?.[snapshot.conversationOutputs.length - 1];
    const answered =
      this.state.messages.length > messagesBefore ||
      (lastOutput?.output?.length ?? 0) > 0 ||
      (lastOutput?.quickReplies?.length ?? 0) > 0 ||
      this.state.activeInputField !== null;
    if (finished && !answered && !isTurnPaused(snapshot as DoneSnapshot, stateBeforeSend)) {
      this.dispatch({
        type: "ADD_MESSAGE",
        message: makeNotice(turnFailureMessage(state === "READY" ? "empty" : "failed", null, this.t)),
      });
    }
  }

  /** Read one streamed turn to its end, then the conversation once more (see `refreshAfterStream`). */
  private async readStream(
    transport: AgentTransport,
    conversationId: string,
    text: string,
    request: { context: Record<string, { type: "string" | "object"; value: unknown }> | undefined; idempotencyKey: string | undefined },
    abort: AbortController,
    turn: TurnContext,
    sendGen: number,
    turnNumber: number,
    failureContext: TurnFailureContext,
  ): Promise<TurnResult> {
    const dispatch = this.dispatch;
    const t = this.t;
    const stopped = () => this.abort !== abort;
    const stream = transport.stream;
    if (!stream) return { outcome: "sent" };
    // A replaced conversation's stream: stop reading it at once, or — with a
    // grace period — drain it so the turn finishes on the server, and abort it
    // when the grace runs out. A subscription rather than a check per event,
    // because the case being bounded is exactly the one where no event comes.
    const grace = this.options.detachedGraceMs;
    let detachTimer: ReturnType<typeof setTimeout> | undefined;
    const unsubscribe =
      grace !== undefined
        ? this.subscribe(() => {
            if (!this.isCurrent(sendGen) && detachTimer === undefined) {
              detachTimer = setTimeout(() => abort.abort(), grace);
              this.draining.set(conversationId, (this.draining.get(conversationId) ?? 0) + 1);
            }
          })
        : null;
    // The controller also breaks the for-await when "done" fires: proxies
    // (Vite dev, nginx) may not forward the SSE close, so the read would
    // hang forever without it.
    let streamDone = false;
    try {
      try {
        for await (const event of stream(conversationId, text, {
          context: request.context,
          signal: abort.signal,
          idempotencyKey: request.idempotencyKey,
        })) {
          // New Conversation mid-stream: stop writing into its replacement.
          if (!this.isCurrent(sendGen)) {
            if (grace === undefined) break;
            if (event.type === "done" || event.type === "error") {
              abort.abort();
              break;
            }
            continue;
          }
          this.options.onStreamEvent?.(event);
          if (this.handleEvent(event, turn)) {
            streamDone = true;
            abort.abort();
            break;
          }
        }
      } catch (e) {
        if (!isAbortError(e)) throw e;
      }
    } finally {
      unsubscribe?.();
      if (detachTimer !== undefined) {
        clearTimeout(detachTimer);
        const left = (this.draining.get(conversationId) ?? 1) - 1;
        if (left > 0) this.draining.set(conversationId, left);
        else this.draining.delete(conversationId);
      }
    }
    // Past this point everything belongs to the turn just read; a swapped
    // conversation abandons it, safety net included.
    if (!this.isCurrent(sendGen)) return { outcome: "sent" };
    // The stream closed cleanly after part of the reply, but without its
    // `done`: a proxy cut it, say. That reply may be truncated and the turn may
    // still be running, so it is a dropped stream like any other — followed,
    // and reported if it never settles — rather than the part on screen
    // passing for the whole answer.
    // With NOTHING of the reply it is the same case, and the worse one: the
    // stream ended empty, so the turn may have run, may still run, or never
    // started. That was a silent end; it is now a turn of unknown outcome.
    // What counts is the reply still on screen (`tokenCount`): a stream whose
    // text was all retracted leaves nothing to pass for the answer, so it is
    // that case too — while `tokensReceived` still marks the message consumed.
    if (
      !streamDone &&
      !stopped() &&
      !turn.failure &&
      (turn.tokenCount > 0 ? !!this.options.reconnectDelaysMs?.length : true)
    ) {
      throw new StreamEndedError();
    }
    if (!streamDone) dispatch({ type: "FINISH_STREAMING" });
    // `done` released the composer, and the post-stream read below is still to
    // come: a send of the same text in that gap must not find this turn's key
    // and be answered with this turn's stored result. A clean `done` settles the
    // submission here; an unreadable one is settled by the read that stands in.
    if (streamDone && !turn.failure && !turn.doneUnreadable && !turn.keepSubmission) this.settle(turn);

    let result: TurnResult = { outcome: "sent" };
    if (turn.failure) {
      const failure = turn.failure;
      // The turn may or may not have been stored (`turn_not_stored` with
      // `store_failure`, an unknown reason): the retry must carry the same key,
      // so the backend can answer it from the first attempt.
      if (failure.class === "unknownOutcome") {
        turn.keepSubmission = true;
        this.markMayRun(turn);
      }
      const handled = await this.presentHostFailure(failure, failureContext);
      if (!handled && this.isCurrent(sendGen)) {
        // The host declined: the controller's own notices, and the turn ends.
        this.presentDefaultStreamError(
          turn,
          failure.kind === "refused",
          failure.class,
          failure.code ?? null,
          failure.message,
          failure.retryable ?? null,
          failure.reason ?? null,
        );
      }
      if (failure.kind === "refused") result = { outcome: "refused", failure };
      if (failure.class === "ended") this.settle(turn);
      if (!this.isCurrent(sendGen)) return result;
    }
    if (this.options.refreshAfterStream === false && !turn.doneUnreadable) return result;

    // `done` is a trimmed snapshot — undoAvailable and redoAvailable are
    // absent — so re-read for them.
    try {
      const after = await transport.read(conversationId, true);
      if (!this.isCurrent(sendGen)) return result;
      // An unreadable `done` left the turn's outcome unapplied; this read of
      // the current step carries the same fields, so it stands in.
      if (turn.doneUnreadable && !stopped()) this.applyDone(after, turn);
      // `done` lowered isProcessing before this read, so a newer turn may
      // have started — and finished — meanwhile. Its flags are the newer.
      if (this.turnsSent === turnNumber) {
        dispatch({
          type: "SET_UNDO_REDO",
          undoAvailable: after.undoAvailable ?? false,
          redoAvailable: after.redoAvailable ?? false,
        });
      }
      // A failing stream sends `error` and closes WITHOUT a `done`, so only
      // this read learns the conversation is ERROR / EXECUTION_INTERRUPTED.
      // But it RACES a Stop: a refresh issued before Stop set
      // EXECUTION_INTERRUPTED lands afterwards with a stale READY. A
      // controller that is no longer current means this turn was stopped.
      // And a READY read straight after this turn announced a pause is the
      // store not having caught up: keep the pause.
      const staleOverPause = turn.announcedPause && after.conversationState === "READY";
      if (after.conversationState && !stopped() && !staleOverPause) {
        dispatch({
          type: "SET_CONVERSATION_STATE",
          state: after.conversationState,
          endReason: after.endReason ?? null,
        });
      }
    } catch {
      // Best effort — unless it was also the only source of the turn's
      // outcome: then end the turn, and say so when nothing of the reply is
      // on screen. The message WAS consumed, so the draft is not handed back.
      if (turn.doneUnreadable && this.isCurrent(sendGen) && !stopped()) {
        this.applyDone(null, turn);
        if (turn.tokenCount === 0) {
          dispatch({ type: "ADD_MESSAGE", message: makeNotice(`⚠️ ${t("conversation.send.connectionLost")}`) });
        }
      }
    }
    return result;
  }

  /** The controller's own notices for a stream `error` frame, and the end of the turn. */
  private presentDefaultStreamError(
    turn: TurnContext,
    unconsumed: boolean,
    cls: TurnFailureClass,
    code: string | null,
    message: string,
    retryable: boolean | null = null,
    reason: string | null = null,
  ): void {
    const dispatch = this.dispatch;
    if (unconsumed && cls === "ended") {
      // The conversation is over. The post-stream read (when a host asks for
      // one) supplies the reason; the footer is the same as for a 410.
      this.withdraw(turn.userMessageId);
      dispatch({ type: "SET_CONVERSATION_STATE", state: "ENDED", endReason: null });
      dispatch({ type: "ADD_MESSAGE", message: makeNotice(this.t("conversation.send.ended")) });
    } else if (cls === "notStored") {
      // The turn ran; its result was not saved. The question and any reply on
      // screen stay, and the notice says what sending again does.
      dispatch({ type: "REMOVE_EMPTY_STREAMING_MESSAGE" });
      dispatch({
        type: "ADD_MESSAGE",
        message: makeNotice(turnFailureMessage("notStored", null, this.t, { retryable, reason })),
      });
    } else if (cls === "unknownOutcome") {
      // It may or may not have been stored: the message stays and the user decides.
      // The retry must carry the same key, so the backend can answer it from the
      // first attempt (the host-less twin of the kept key in `readStream`).
      turn.keepSubmission = true;
      this.markMayRun(turn);
      dispatch({ type: "REMOVE_EMPTY_STREAMING_MESSAGE" });
      dispatch({
        type: "ADD_MESSAGE",
        message: makeNotice(turnFailureMessage("unknownOutcome", null, this.t, { stale: this.keyStale(turn) })),
      });
    } else if (unconsumed) {
      // Refused before it ran — the streaming twin of a 409. Withdraw the
      // optimistic bubble and hand the draft (a secret included, masked)
      // back. The refresh after the stream picks up the paused state.
      this.withdraw(turn.userMessageId);
      dispatch({
        type: "ADD_MESSAGE",
        message: makeNotice(turnFailureMessage("notAccepted", null, this.t, { code, message })),
      });
    } else if (turn.tokenCount === 0) {
      dispatch({ type: "REMOVE_EMPTY_STREAMING_MESSAGE" });
      dispatch({ type: "ADD_MESSAGE", message: makeNotice(`⚠️ ${message}`) });
    } else {
      dispatch({ type: "APPEND_TO_LAST_AGENT", token: `\n\n⚠️ ${message}` });
    }
    dispatch({ type: "FINISH_STREAMING" });
    dispatch({ type: "SET_PROCESSING", value: false });
  }

  /** Hand a failure to the host, then end the turn whatever it did. */
  private async presentHostFailure(failure: TurnFailure, context: TurnFailureContext): Promise<boolean> {
    const present = this.options.presentFailure;
    if (!present) return false;
    const handled = await present(failure, context);
    if (handled && context.isCurrent()) {
      this.pendingTurns.delete(context.userMessageId);
      this.dispatch({ type: "FINISH_STREAMING" });
      this.dispatch({ type: "SET_PROCESSING", value: false });
    }
    return handled;
  }

  /** Called when a turn starts (the follow-to-bottom hand-off). */
  onTurnStart?: () => void;

  private async handleSendFailure(
    err: unknown,
    ctx: {
      sendGen: number;
      turn: TurnContext;
      turnId: string;
      conversationId: string | null;
      stopped: () => boolean;
      failureContext: TurnFailureContext;
    },
  ): Promise<TurnResult> {
    const { sendGen, turn, turnId, conversationId, stopped, failureContext } = ctx;
    const dispatch = this.dispatch;
    const t = this.t;
    const transport = this.transport;
    const status = statusOf(err);
    const partial = turn.tokensReceived > 0;
    // The error body's code decides only where it is mapped (ended, paused, not
    // stored); any other code leaves the status to classify, as before.
    const body = errorBodyOf(err);
    const code = mappedCode(body.code);
    const reach: Reach | undefined = status === null || status === 0 ? this.reachOf(err, partial, turn.offlineAtSend) : undefined;
    let cls = classifyTurnFailure({ status, code, partial, reach, reason: body.reason });
    const build = (): TurnFailure => ({
      class: cls,
      kind: isRefusal(cls) ? "refused" : "failed",
      status,
      code,
      message: errorMessage(err),
      error: err,
      partial,
      retryable: body.retryable,
      reason: body.reason,
    });
    const resultOf = (failure: TurnFailure): TurnResult => ({ outcome: isRefusal(failure.class) ? "refused" : "failed", failure });
    // A failure after New Conversation belongs to the turn the user abandoned.
    if (!this.isCurrent(sendGen)) return resultOf(build());
    // Stop (or New conversation) ended this turn on purpose; whoever stopped it
    // reset the UI, and the abort must not be reported as a failure.
    if (transport.mode !== "local" && stopped()) return { outcome: "sent" };

    // The server may have the turn (a dropped connection, a 408, a gateway
    // timeout, a stream that ended empty) and may still be running it. Follow it
    // before calling it lost: a read that holds the turn's own step settles it.
    let discardedByServer = false;
    if (cls === "unknownOutcome" && conversationId && this.options.reconnectDelaysMs?.length) {
      const followed = await this.followDroppedTurn(conversationId, sendGen, turn, stopped);
      if (followed === "applied") return { outcome: "sent", recovered: true };
      if (followed === "taken" || !this.isCurrent(sendGen) || stopped()) return { outcome: "sent" };
      if (followed === "discarded") {
        // Still presented as the dropped connection it was, below; but the
        // turn on screen is no step, and the next action must know.
        dispatch({ type: "SET_CONVERSATION_STATE", state: "EXECUTION_INTERRUPTED" });
        this.setTurnDiscarded(turn, true);
        discardedByServer = true;
      }
    }
    if (discardedByServer && !partial) {
      // Nothing of the reply arrived and the server provably holds nothing of the
      // turn: it is a stopped turn now, not one the agent "may still be working
      // on". That notice, or a host's banner saying so, would contradict this one.
      this.pendingTurns.delete(turnId);
      dispatch({ type: "REMOVE_EMPTY_STREAMING_MESSAGE" });
      dispatch({ type: "FINISH_STREAMING" });
      dispatch({ type: "SET_PROCESSING", value: false });
      dispatch({ type: "SET_THINKING", value: false });
      dispatch({ type: "SET_ESCALATING", value: false });
      dispatch({ type: "SET_ACTIVE_TOOL", tool: null });
      this.confirmTurnDiscarded(turn);
      return resultOf(build());
    }

    // A 409 is a pause only when the conversation reads AWAITING_HUMAN — it
    // also answers "processing another turn", "agent version mismatch" and "the
    // conversation changed while your message was queued". The read also
    // refreshes what the composer shows.
    let readState: ConversationSnapshot | null = null;
    if ((status === 409 || cls === "ended") && conversationId) {
      try {
        readState = await transport.read(conversationId, true);
      } catch {
        // best effort: a 409 stays a refusal, an ended conversation has no reason
      }
      if (!this.isCurrent(sendGen)) return resultOf(build());
      if (status === 409 && cls === "notAccepted") {
        if (readState?.conversationState === "AWAITING_HUMAN") cls = "paused";
        // A retry of a submission that may still be running: the server's "busy"
        // is the first attempt, not a refusal of this one. The message stays.
        else if (turn.reusedKey && readState?.conversationState === "IN_PROGRESS") cls = "unknownOutcome";
      }
    }
    if (cls === "unknownOutcome") this.markMayRun(turn);
    const failure = build();
    if (readState) failure.conversation = readState;
    if (cls === "ended") failure.endReason = readState?.endReason ?? null;
    const result = resultOf(failure);
    // An ended conversation takes no more turns; every other submission that did
    // not end as sent keeps its key for the retry.
    if (cls === "ended") this.settle(turn);

    // Keep the send locked while the host presents the failure (it may await a
    // read); clear the processing state only once it has finished.
    const handled = await this.presentHostFailure(failure, failureContext);
    if (!this.isCurrent(sendGen)) return result;
    dispatch({ type: "SET_PROCESSING", value: false });
    dispatch({ type: "SET_THINKING", value: false });
    // This path never reaches FINISH_STREAMING, so clear these here too.
    dispatch({ type: "SET_ESCALATING", value: false });
    dispatch({ type: "SET_ACTIVE_TOOL", tool: null });
    if (handled) {
      // After the host's own lines, so the notice is the last word on the turn.
      if (discardedByServer) this.confirmTurnDiscarded(turn);
      return result;
    }

    if (cls === "ended") {
      // The conversation has ended (410 GONE) and the turn was never consumed.
      // An agent update that retired the conversation's version gets its own
      // footer instead of the generic notice.
      this.withdraw(turnId);
      dispatch({ type: "SET_CONVERSATION_STATE", state: "ENDED", endReason: failure.endReason ?? null });
      if (failure.endReason !== END_REASON_AGENT_VERSION_RETIRED) {
        dispatch({ type: "ADD_MESSAGE", message: makeNotice(t("conversation.send.ended")) });
      }
      return result;
    }

    if (cls === "notStored") {
      dispatch({ type: "REMOVE_EMPTY_STREAMING_MESSAGE" });
      dispatch({ type: "FINISH_STREAMING" });
      dispatch({
        type: "ADD_MESSAGE",
        message: makeNotice(turnFailureMessage("notStored", status, t, { retryable: body.retryable, reason: body.reason })),
      });
      return result;
    }

    if (cls === "paused" || cls === "notAccepted") {
      // Refused and NEVER consumed. Withdraw the bubble, hand the text back, and
      // say why (each status has its own copy: the remedies differ — sign in
      // again, shorten, wait, ask the operator). The server's own text is an
      // operator instruction, not something to show an end user.
      this.withdraw(turnId);
      dispatch({
        type: "ADD_MESSAGE",
        message: makeNotice(turnFailureMessage(cls, status, t, { code: failure.code, message: failure.message })),
      });
      if (readState?.conversationState) {
        dispatch({
          type: "SET_CONVERSATION_STATE",
          state: readState.conversationState,
          endReason: readState.endReason ?? null,
        });
      }
      return result;
    }

    console.error("Failed to send message:", err);
    if (!partial && cls === "unknownOutcome") {
      // Nothing of the answer arrived and the server may still be working on
      // it: the message STAYS (it is not lost, and sending it again repeats the
      // same Idempotency-Key, so the turn runs once). Only the empty
      // placeholder goes.
      dispatch({ type: "REMOVE_EMPTY_STREAMING_MESSAGE" });
      dispatch({ type: "FINISH_STREAMING" });
      dispatch({
        type: "ADD_MESSAGE",
        message: makeNotice(turnFailureMessage("unknownOutcome", status, t, { stale: this.keyStale(turn) })),
      });
      return result;
    }
    // From here the failure is a server error, or a dropped connection with part
    // of the reply on screen.
    if (!partial) {
      // Nothing of the answer arrived: take the bubble back and put the text in
      // the composer again (withdraw also drops the empty placeholder).
      this.withdraw(turnId);
      dispatch({ type: "FINISH_STREAMING" });
      dispatch({ type: "ADD_MESSAGE", message: makeNotice(t("conversation.send.failed")) });
      return result;
    }
    // Part of the answer is already on screen. Keep it, say it may be cut
    // short, and re-read: the server may have finished the turn, or still be
    // running it — the next send must not run on a guessed state.
    this.pendingTurns.delete(turnId);
    dispatch({ type: "FINISH_STREAMING" });
    dispatch({ type: "APPEND_TO_LAST_AGENT", token: `\n\n⚠️ ${t("conversation.send.connectionLost")}` });
    if (discardedByServer) this.confirmTurnDiscarded(turn);
    if (conversationId) {
      try {
        const after = await transport.read(conversationId, true);
        if (!this.isCurrent(sendGen) || stopped()) return result;
        if (this.turnWasDiscarded(after, turn)) {
          this.setTurnDiscarded(turn, true);
          this.confirmTurnDiscarded(turn);
        }
        dispatch({
          type: "SET_UNDO_REDO",
          undoAvailable: after.undoAvailable ?? false,
          redoAvailable: after.redoAvailable ?? false,
        });
        if (after.conversationState) {
          dispatch({ type: "SET_CONVERSATION_STATE", state: after.conversationState, endReason: after.endReason ?? null });
        }
      } catch {
        // best effort
      }
    }
    return result;
  }

  /** Could a request that failed without a status have reached the server? */
  private reachOf(err: unknown, partial: boolean, offlineAtSend: boolean): Reach {
    // A stream that ended or broke with part of the reply on screen was answered.
    if (err instanceof StreamEndedError || partial) return "maybeReached";
    // A plain Error thrown by client code is a bug, not "the agent is still working".
    if (!isNetworkError(err)) return "bug";
    // Not sent only when that is established: offline when it was sent and still
    // offline now. Going offline after the send, a refused cross-origin preflight,
    // a response that failed its CORS check and a connection dropped after the
    // request went out all reject alike, and the turn may be running: the message
    // stays and the outcome is unknown, so a resend cannot run it twice unseen.
    if (offlineAtSend && isOffline()) return "notReached";
    return "maybeReached";
  }

  /**
   * Re-read a turn whose stream dropped until it settles on the server, then
   * apply it as its `done` would have been.
   *
   * A read is trusted only when it provably holds THIS turn: its latest step
   * differs from the one stored before the turn was sent (`turn.baseline`).
   * The backend keeps a running say turn in memory and stores it only when it
   * completes, so every read during the turn answers READY with the PREVIOUS
   * step — taking that for the outcome replaced the partial reply with the
   * previous answer and called the turn finished.
   *
   * @returns `applied` when the settled turn was applied, `taken` when Stop or
   *   a new conversation took the turn over meanwhile, `discarded` when a read
   *   showed the server cancelled it, `unsettled` when no read proved it
   *   settled within `reconnectDelaysMs` (or nothing could be proven, the
   *   baseline being unknown).
   */
  private async followDroppedTurn(
    conversationId: string,
    sendGen: number,
    turn: TurnContext,
    stopped: () => boolean,
  ): Promise<"applied" | "taken" | "unsettled" | "discarded"> {
    const taken = () => !this.isCurrent(sendGen) || stopped();
    this.dispatch({ type: "SET_RECONNECTING", value: true });
    try {
      await turn.baselineRead;
      if (taken()) return "taken";
      // Without the step before the turn, no read can show the turn settled.
      if (turn.baseline === null) return "unsettled";
      for (const delay of this.options.reconnectDelaysMs ?? []) {
        await sleep(delay);
        if (taken()) return "taken";
        let snapshot: Partial<ConversationSnapshot> | undefined;
        try {
          snapshot = await this.transport.read(conversationId, true);
        } catch {
          continue; // still offline: try again at the next delay
        }
        if (taken()) return "taken";
        const mark = latestStepMark(snapshot);
        // The server cancelled the turn (a dropped stream cancels it there by
        // default) and stored nothing of it.
        if (this.turnWasDiscarded(snapshot, turn)) return "discarded";
        // Still the step before this turn: the turn is running (or was never stored).
        if (mark === null || mark === turn.baseline) continue;
        if (!snapshot?.conversationState || snapshot.conversationState === "IN_PROGRESS") continue;
        this.applyDone(snapshot as DoneSnapshot, turn);
        return "applied";
      }
      return "unsettled";
    } finally {
      if (this.isCurrent(sendGen)) this.dispatch({ type: "SET_RECONNECTING", value: false });
    }
  }

  /**
   * Whether a read shows that the server cancelled this turn and stored
   * nothing of it: EXECUTION_INTERRUPTED, a state the turn did not start in,
   * over the very step that was the latest before the turn was sent. Without
   * that step's mark nothing is proven.
   */
  private turnWasDiscarded(snapshot: Partial<ConversationSnapshot> | undefined, turn: TurnContext): boolean {
    if (turn.baseline === null || snapshot?.conversationState !== "EXECUTION_INTERRUPTED") return false;
    if (turn.stateBeforeSend === "EXECUTION_INTERRUPTED") return false;
    return latestStepMark(snapshot) === turn.baseline;
  }

  /* ─── Undo, redo, retry ─────────────────────── */

  private async moveStep(move: "undo" | "redo"): Promise<void> {
    const conversationId = this.state.conversationId;
    // The managed route has no agent id; requiring one made these inert there.
    if (!conversationId) return;
    // The last thing on screen is a turn the server never stored: undoing it
    // takes it off the screen. `/undo` would take back the turn BEFORE it.
    if (move === "undo" && this.dropDiscardedTurn()) return;
    const gen = this.currentGeneration;
    if (this.transport.mode === "local") return;
    const dispatch = this.dispatch;
    try {
      dispatch({ type: "SET_PROCESSING", value: true });
      dispatch({ type: "SET_HISTORY_BUSY" });
      // Both answer 200 with an EMPTY body; re-read the snapshot to rebuild.
      await (move === "undo" ? this.transport.undo(conversationId) : this.transport.redo(conversationId));
      // Undo and redo rewrite the history: the same words next are a new message.
      // Not once the generation moved on (a resume, a new conversation): the pending
      // submission is that generation's by then, and its retry needs its key.
      if (this.isCurrent(gen)) this.forgetSubmission();
      const snapshot = await this.transport.read(conversationId);
      // A New Conversation meanwhile must not get the old history.
      if (!this.isCurrent(gen)) return;
      this.applyHistorySnapshot(
        snapshot,
        move === "undo" ? { undoAvailable: false, redoAvailable: true } : { undoAvailable: true, redoAvailable: false },
      );
    } catch (err) {
      // 409 is expected while the conversation is paused or a turn is running —
      // availability is deliberately NOT pause-aware server-side.
      const notNow = err instanceof ApiError && err.status === 409;
      // A refused rewrite (409) changed nothing, and the unsettled turn's retry
      // needs its key. Any other failure may have rewritten the history (the
      // answer was lost), so the same words next are a new message.
      if (!notNow && this.isCurrent(gen)) this.forgetSubmission();
      if (!this.isCurrent(gen)) return;
      const key =
        move === "undo"
          ? notNow
            ? "conversation.undo.notNow"
            : "conversation.undo.failed"
          : notNow
            ? "conversation.redo.notNow"
            : "conversation.redo.failed";
      dispatch({ type: "ADD_MESSAGE", message: makeNotice(this.t(key)) });
    } finally {
      if (this.isCurrent(gen)) dispatch({ type: "SET_PROCESSING", value: false });
    }
  }

  undo(): Promise<void> {
    return this.moveStep("undo");
  }

  redo(): Promise<void> {
    return this.moveStep("redo");
  }

  /**
   * Rerun the last step after an ERROR or EXECUTION_INTERRUPTED — or, when the
   * transcript ends in a turn the server discarded (Stop took), send that turn
   * again: `/rerun` re-executes the last STORED step, which is the turn before it.
   */
  async retry(): Promise<void> {
    const conversationId = this.state.conversationId;
    if (!conversationId) return;
    this.forgetSubmission();
    if (this.discardedTurn) {
      await this.resendDiscardedTurn();
      return;
    }
    const gen = this.currentGeneration;
    const dispatch = this.dispatch;
    dispatch({ type: "SET_PROCESSING", value: true });
    dispatch({ type: "SET_HISTORY_BUSY" });
    // A rerun replaces the last step's reply, so a rating given to the old one
    // no longer applies (the server keeps it; the client forgets it).
    const rerunStep = lastStepIndex(this.state.messages);
    try {
      await this.transport.rerun(conversationId);
      if (this.isCurrent(gen) && rerunStep !== null) this.options.onStepRerun?.(rerunStep);
      const snapshot = await this.transport.read(conversationId, true);
      if (!this.isCurrent(gen)) return;
      if (snapshot.conversationState) {
        dispatch({ type: "SET_CONVERSATION_STATE", state: snapshot.conversationState, endReason: snapshot.endReason ?? null });
      }
      // Retry re-reads the same step that failed; its output is already shown.
      this.applySnapshot(snapshot, { dedupe: true });
    } catch (err) {
      if (!this.isCurrent(gen)) return;
      dispatch({
        type: "ADD_MESSAGE",
        message: makeNotice(
          err instanceof ApiError && err.status === 409
            ? this.t("conversation.retry.nothing")
            : this.t("conversation.retry.failed"),
        ),
      });
    } finally {
      if (this.isCurrent(gen)) dispatch({ type: "SET_PROCESSING", value: false });
    }
  }

  /* ─── Pause (HITL), cancel, stop ────────────── */

  setApprovalStatus(status: ApprovalStatus | null): void {
    this.dispatch({ type: "SET_APPROVAL_STATUS", status });
  }

  /**
   * The pause ended — by a reviewer, or by timeout policy. Nothing was pushed,
   * so re-read to pick up the resumed turn. Resolves false to keep a watch
   * alive: a dropped refresh must not strand the client in a pause it can never
   * leave.
   */
  async refreshAfterPause(isStale: () => boolean): Promise<boolean> {
    const conversationId = this.state.conversationId;
    if (!conversationId) return false;
    try {
      const snapshot = await this.transport.read(conversationId, true);
      // Torn down meanwhile (a restart): applying it would graft the old
      // conversation onto the new one.
      if (isStale()) return true;
      // Re-reading the step that was already rendered when the turn paused.
      this.applySnapshot(snapshot, { dedupe: true });
      return true;
    } catch (err) {
      console.error("Failed to refresh after approval:", err);
      return false;
    }
  }

  /**
   * Show what a pause decided elsewhere led to. The decider's `/resume` runs the
   * turn on no stream this host holds, and approval-status reports the pause
   * resolved as soon as it reads IN_PROGRESS: re-read until the resumed turn
   * has settled, holding the composer (`isProcessing`) meanwhile, then apply
   * the read as the post-approval refresh does. Call after `pauseResolved`.
   *
   * @param isStale True once the host replaced the conversation; nothing is written then.
   * @param delaysMs When to read again while the turn still runs (milliseconds, one read each).
   */
  async followResolvedPause(
    isStale: () => boolean,
    delaysMs: readonly number[] = RESOLVED_PAUSE_DELAYS_MS,
  ): Promise<void> {
    const conversationId = this.state.conversationId;
    if (!conversationId || this.transport.mode === "local") return;
    this.dispatch({ type: "SET_PROCESSING", value: true });
    try {
      for (const delay of [0, ...delaysMs]) {
        if (delay > 0) await sleep(delay);
        if (isStale()) return;
        let snapshot: Partial<ConversationSnapshot>;
        try {
          snapshot = await this.transport.read(conversationId, true);
        } catch {
          continue;
        }
        if (isStale()) return;
        if (snapshot.conversationState === "IN_PROGRESS") continue;
        this.applySnapshot(snapshot, { dedupe: true });
        return;
      }
    } finally {
      if (!isStale()) this.dispatch({ type: "SET_PROCESSING", value: false });
    }
  }

  /**
   * A pause the host was showing ended elsewhere — another reviewer, the
   * approvals inbox, the timeout policy — and the host is not re-reading the
   * conversation (refreshAfterPause does, and needs no call to this).
   *
   * The state held here is what the next send is judged against: left at
   * AWAITING_HUMAN, a next turn that pauses again reads exactly like one the
   * server dropped into a paused conversation (isSkippedTurn), so its message
   * was withdrawn as "not sent" and the new pause was never announced.
   *
   * @param state What the conversation is now, when the host knows it — a
   *   cancel leaves it EXECUTION_INTERRUPTED. READY otherwise: any state that
   *   is not a skip state lets the next turn's own `done` speak for itself.
   */
  pauseResolved(state: ConversationState = "READY"): void {
    this.dispatch({ type: "SET_APPROVAL_STATUS", status: null });
    if (this.state.conversationState === "AWAITING_HUMAN") {
      this.dispatch({ type: "SET_CONVERSATION_STATE", state });
    }
  }

  /** Cancel a paused turn (the paused card's button). */
  async cancel(): Promise<void> {
    const conversationId = this.state.conversationId;
    if (!conversationId) return;
    const gen = this.currentGeneration;
    const dispatch = this.dispatch;
    try {
      dispatch({ type: "SET_PROCESSING", value: true });
      dispatch({ type: "SET_HISTORY_BUSY" });
      await this.transport.cancel(conversationId);
      // These describe the conversation that was cancelled, not one started since.
      if (!this.isCurrent(gen)) return;
      dispatch({ type: "SET_APPROVAL_STATUS", status: null });
      dispatch({ type: "SET_CONVERSATION_STATE", state: "EXECUTION_INTERRUPTED" });
      dispatch({ type: "ADD_MESSAGE", message: makeNotice(this.t("conversation.send.cancelled")) });
    } catch (err) {
      if (!this.isCurrent(gen)) return;
      if (err instanceof ApiError && err.status === 409) {
        // Nothing to cancel — it resolved between render and click.
        dispatch({ type: "SET_APPROVAL_STATUS", status: null });
      } else {
        console.error("Cancel failed:", err);
      }
    } finally {
      if (this.isCurrent(gen)) dispatch({ type: "SET_PROCESSING", value: false });
    }
  }

  /** Stop generating: abort the read at once, then ask the server to stop. */
  async stop(): Promise<void> {
    const dispatch = this.dispatch;
    // The composer is released at once (a cancel can take a while), so a turn
    // sent while the cancel is in flight is not the one stopped: captured here,
    // before anything is awaited.
    const turns = this.turnsSent;
    const stoppedTurn = this.activeTurn;
    this.abort?.abort();
    this.abort = null;
    // Stopping before the first token left an empty bubble reading "No response".
    dispatch({ type: "REMOVE_EMPTY_STREAMING_MESSAGE" });
    dispatch({ type: "FINISH_STREAMING" });
    dispatch({ type: "SET_PROCESSING", value: false });
    dispatch({ type: "SET_THINKING", value: false });

    const conversationId = this.state.conversationId;
    if (!conversationId || this.transport.mode === "local") return;
    const gen = this.currentGeneration;
    // A cancelled turn is discarded by the server, so from here the turn on
    // screen is no step: marked at once, because the actions that address "the
    // last step" (rerun, undo) are offered again the moment the composer is
    // released, and taken back below if the turn turns out to have been stored.
    this.setTurnDiscarded(stoppedTurn, true);
    // The reply bubble Stop left on screen: replaced if the turn ran on.
    const last = this.state.messages[this.state.messages.length - 1];
    const partialId = last?.role === "agent" && last.kind !== "notice" ? last.id : null;
    let finished = false;
    // A new conversation, or a turn sent after Stop: neither is the turn stopped.
    // Nor is anything once its question has left the screen (undone, dropped, or
    // a transcript rebuilt by a history move): a step stored after that is not
    // this turn's, however the follow would read it.
    const stoppedId = stoppedTurn?.userMessageId ?? null;
    const moved = () =>
      !this.isCurrent(gen) ||
      this.turnsSent !== turns ||
      (stoppedId !== null && !this.state.messages.some((m) => m.id === stoppedId));
    // The step stored before the stopped turn: read as the turn was sent or,
    // for a turn this controller did not send (a host's own), now — before the
    // cancel. Any read issued after the send sees either the step before the
    // turn or the turn's own; the second only makes every check unprovable.
    const baseline = this.options.stopVerifyDelaysMs?.length
      ? stoppedTurn?.baselineRead
        ? stoppedTurn.baselineRead.then(() => stoppedTurn.baseline)
        : this.transport.read(conversationId, true).then(latestStepMark, () => null)
      : Promise.resolve(null);
    try {
      await this.transport.cancel(conversationId);
      if (moved()) return;
      dispatch({ type: "SET_CONVERSATION_STATE", state: "EXECUTION_INTERRUPTED" });
    } catch (err) {
      if (moved()) return;
      if (statusOf(err) === 409) {
        // Nothing to cancel: the turn had already finished on the server.
        finished = true;
        this.setTurnDiscarded(stoppedTurn, false);
      } else {
        console.error("Stop failed:", err);
        // The cancel never arrived: the turn may well run on and be stored.
        this.setTurnDiscarded(stoppedTurn, false);
        dispatch({ type: "ADD_MESSAGE", message: makeNotice(this.t("conversation.stop.unreachable")) });
        return;
      }
    }
    await this.verifyStop(conversationId, {
      moved,
      finished,
      partialId,
      baseline,
      stateBefore: stoppedTurn ? stoppedTurn.stateBeforeSend : null,
      turn: stoppedTurn,
    });
  }

  /**
   * Whether Stop took. A `200` from `/cancel` only says the request was
   * accepted: it raises a flag on the running turn, and on another pod of a
   * cluster the turn can run on and store its reply anyway (docs/hitl.md). A
   * `409` says there was nothing to cancel. So read the conversation again,
   * until a read settles the stopped turn — one way or the other — or the
   * delays run out. A turn sent meanwhile, or a new conversation, ends it.
   *
   * A read settles it only when it is provably about THIS turn. The backend
   * stores a say turn only when it completes, so a read while it runs answers
   * READY with the previous step. A read whose latest step differs from the one
   * stored before the turn (`baseline`) holds the turn's own step: it ran
   * on, and its reply replaces the part Stop left. A cancelled turn is never
   * stored; its settlement records EXECUTION_INTERRUPTED over the previous
   * step, so a stopped state the turn did not start in, over that step, says
   * Stop took.
   */
  private async verifyStop(
    conversationId: string,
    stop: {
      moved: () => boolean;
      finished: boolean;
      partialId: string | null;
      /** The mark of the step stored before the stopped turn (null: unknown). */
      baseline: Promise<string | null>;
      /** The state the stopped turn was sent in, when this controller sent it. */
      stateBefore: ConversationState | null;
      /** The stopped turn, when this controller sent it. */
      turn: TurnContext | null;
    },
  ): Promise<void> {
    const { moved, finished, partialId, stateBefore, turn } = stop;
    const delays = this.options.stopVerifyDelaysMs ?? [];
    if (!delays.length) {
      // Nothing is re-read: the accepted cancel is all there is to go on.
      if (!finished) this.confirmTurnDiscarded(turn);
      return;
    }
    const baseline = await stop.baseline;
    if (moved()) return;
    let running = false;
    for (const delay of delays) {
      await sleep(delay);
      if (moved()) return;
      let snapshot: Partial<ConversationSnapshot> | undefined;
      try {
        snapshot = await this.transport.read(conversationId, true);
      } catch {
        continue;
      }
      if (moved()) return;
      const state = snapshot?.conversationState;
      if (!state) continue;
      const mark = latestStepMark(snapshot);
      const ownStep = baseline !== null && mark !== null && mark !== baseline;
      if (ownStep && state !== "IN_PROGRESS") {
        // It finished on the server — ENDED included: its reply replaces the part Stop left.
        // It was stored after all, so it is a step like any other.
        this.setTurnDiscarded(turn, false);
        this.dispatch({ type: "SET_CONVERSATION_STATE", state, endReason: snapshot?.endReason ?? null });
        if (partialId) {
          this.dispatch({ type: "REPLACE_MESSAGES", messages: this.state.messages.filter((m) => m.id !== partialId) });
        }
        this.dispatch({ type: "ADD_MESSAGE", message: makeNotice(this.t("conversation.stop.finished")) });
        this.applySnapshot(snapshot ?? {}, { dedupe: true });
        return;
      }
      if (!ownStep && baseline !== null && STOPPED_STATES.has(state) && state !== stateBefore) {
        // Stop took (or the conversation was ended meanwhile): record what the server says.
        this.dispatch({ type: "SET_CONVERSATION_STATE", state, endReason: snapshot?.endReason ?? null });
        this.confirmTurnDiscarded(turn);
        return;
      }
      // Not settled yet: the turn is still running, or nothing can be proven.
      running = state === "IN_PROGRESS" || (baseline !== null && !STOPPED_STATES.has(state));
    }
    // The delays ran out on a turn still provably running: say so, rather than
    // leave "stopped" standing over a turn that may yet land its reply.
    if (moved() || finished) return;
    if (running) {
      // Not stopped as far as anyone can tell: its step may yet be stored.
      this.setTurnDiscarded(turn, false);
      this.dispatch({ type: "ADD_MESSAGE", message: makeNotice(this.t("conversation.stop.stillRunning")) });
    } else if (baseline !== null) {
      // The cancel was accepted and no read shows the turn alive or stored.
      this.confirmTurnDiscarded(turn);
    } else {
      // Without the step before the turn no read proves anything about the turn:
      // take back the mark Stop put on it, so it stays unverified (no discard
      // confirmation, so no discard-only retry or undo, which could send a turn
      // the server stored a second time).
      this.setTurnDiscarded(turn, false);
    }
  }

  /* ─── A turn the server discarded ───────────── */

  /**
   * The turn at the end of the transcript that was stopped and that the server
   * did not store, or null. Its bubbles are still on screen (marked
   * `discarded`), but the conversation's last step is the turn before it: a
   * host that calls `/rerun` or `/undo` itself asks this first, and sends the
   * turn again (`retry`), takes it off the screen (`dropDiscardedTurn`) or
   * hands its text back (`withdrawDiscardedTurn`) instead.
   */
  get discardedTurn(): { userMessageId: string; text: string; isSecret: boolean } | null {
    const record = this.discarded;
    if (!record) return null;
    const message = this.state.messages.find((m) => m.id === record.userMessageId);
    // Gone with a rebuilt transcript (a reload, an undo), or stored after all.
    if (!message?.discarded) return null;
    return { userMessageId: record.userMessageId, text: record.input.text, isSecret: record.input.isSecret };
  }

  /** Mark a stopped turn's bubbles as not stored, or take the mark back. */
  private setTurnDiscarded(turn: TurnContext | null, value: boolean): void {
    const userMessageId = turn?.userMessageId;
    if (!turn?.input || !userMessageId) return;
    this.dispatch({ type: "SET_TURN_DISCARDED", userMessageId, value });
    if (value) {
      // Marked twice (a read after the one that proved it): the record, and the
      // notice it may already have written, stay.
      if (this.discarded?.userMessageId !== userMessageId) {
        this.discarded = { userMessageId, input: turn.input, noticeId: null };
      }
    } else if (this.discarded?.userMessageId === userMessageId) {
      this.discarded = null;
    }
  }

  /** The stop is settled and the turn was not stored: say so, once. */
  private confirmTurnDiscarded(turn: TurnContext | null): void {
    const record = this.discarded;
    if (!record || record.userMessageId !== turn?.userMessageId || record.noticeId) return;
    if (!this.discardedTurn) return;
    const notice = makeNotice(this.t("conversation.stop.discarded"));
    record.noticeId = notice.id;
    this.dispatch({ type: "ADD_MESSAGE", message: notice });
  }

  /** The transcript without the discarded turn's bubbles and its notice. */
  private withoutDiscarded(record: DiscardedTurn, keepUserMessage: boolean): ConversationMessage[] {
    // Only this turn's span, from its user message to the next user message:
    // an earlier stopped turn is also flagged `discarded` and keeps its bubbles.
    const messages = this.state.messages;
    const start = messages.findIndex((m) => m.id === record.userMessageId);
    const next = messages.findIndex((m, i) => i > start && m.role === "user");
    const end = next === -1 ? messages.length : next;
    return messages.filter((m, i) => {
      if (m.id === record.noticeId) return false;
      if (m.id === record.userMessageId) return keepUserMessage;
      return !(i > start && i < end && m.discarded);
    });
  }

  /**
   * Take the discarded turn off the screen. Nothing is asked of the server:
   * it holds nothing of the turn.
   *
   * @returns false when the transcript does not end in a discarded turn.
   */
  dropDiscardedTurn(): boolean {
    const record = this.discarded;
    if (!record || !this.discardedTurn) return false;
    this.discarded = null;
    // The turn that supersedes an earlier stopped turn is gone: that one ends the transcript again.
    const superseded = this.supersededDiscard;
    if (superseded?.turnId === record.userMessageId) {
      this.supersededDiscard = null;
      this.discarded = superseded.record;
    }
    this.dispatch({ type: "REPLACE_MESSAGES", messages: this.withoutDiscarded(record, false) });
    return true;
  }

  /**
   * Take the discarded turn off the screen and hand its input back to the
   * composer (`restoreDraft`, its files, secret mode for a secret), as for a
   * refused turn. "Edit" on a stopped message is this, not `/undo`.
   *
   * @returns What the turn sent, or null when there is no discarded turn.
   */
  withdrawDiscardedTurn(): { text: string; isSecret: boolean } | null {
    const record = this.discarded;
    if (!record || !this.discardedTurn) return null;
    this.discarded = null;
    this.dispatch({ type: "REPLACE_MESSAGES", messages: this.withoutDiscarded(record, true) });
    this.dispatch({
      type: "WITHDRAW_LAST_USER_MESSAGE",
      messageId: record.userMessageId,
      draft: record.input.text,
      attachments: record.input.composerAttachments,
      wasSecret: record.input.isSecret,
    });
    return { text: record.input.text, isSecret: record.input.isSecret };
  }

  /** Send the discarded turn again, as the new turn it is for the server. */
  private async resendDiscardedTurn(): Promise<void> {
    const record = this.discarded;
    if (!record || !this.discardedTurn) return;
    if (this.state.isProcessing) return;
    if (this.options.canSend && !this.options.canSend()) return;
    this.discarded = null;
    this.dispatch({ type: "REPLACE_MESSAGES", messages: this.withoutDiscarded(record, false) });
    const { input } = record;
    // Its composer files were cleared when it was first sent: staged again, they
    // travel with the new turn.
    for (const attachment of input.composerAttachments) this.dispatch({ type: "ADD_ATTACHMENT", attachment });
    await this.send(input.text, input.isSecret, input.hostAttachments ? { attachments: input.hostAttachments } : {});
  }

  /* ─── Restart ───────────────────────────────── */

  /** Abandon whatever is in flight and clear: the next open starts from nothing. */
  reset(): void {
    // Without this the old stream kept writing tokens, state and undo/redo
    // flags into the NEW conversation. With a grace period the stream is left
    // to drain (the generation check keeps it from writing) and aborted later.
    if (this.options.detachedGraceMs === undefined) this.abort?.abort();
    this.abort = null;
    this.generation += 1;
    this.submission = null;
    this.pendingTurns.clear();
    this.discarded = null;
    this.supersededDiscard = null;
    this.forgetSecrets();
    this.dispatch({ type: "CLEAR_MESSAGES" });
  }

  /**
   * Drop the raw texts of secret turns. They belong to the conversation being
   * left; a controller that outlives it (the Manager's is app-wide) would
   * otherwise keep every secret typed this session in memory across agents
   * and logout. A host that replaces the transcript in its own store, without
   * `reset()`, calls this.
   */
  forgetSecrets(): void {
    this.secretTexts.clear();
  }

  /** New conversation (or Start over): abandon this one and open a fresh one. */
  async restart(): Promise<void> {
    this.reset();
    await this.open(true);
  }

  /** The conversation could not be opened: try the same one again. */
  async retryStart(): Promise<void> {
    this.reset();
    await this.open(false);
  }
}

/** `chars` of a `stream_retracted` payload, or undefined when absent or unreadable. */
function parseRetractedChars(data: string): number | undefined {
  try {
    const parsed = JSON.parse(data) as Record<string, unknown>;
    return typeof parsed.chars === "number" && Number.isFinite(parsed.chars) && parsed.chars >= 0 ? parsed.chars : undefined;
  } catch {
    return undefined;
  }
}
