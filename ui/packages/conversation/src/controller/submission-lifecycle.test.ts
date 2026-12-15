/* ──────────────────────────────────────────────
   When a kept Idempotency-Key may be reused, and what a failure without a status means

   A key is kept while a submission's outcome is unsettled so that a retry runs
   the turn once. It must never survive into a NEW message (a resumed or rewound
   conversation, a long wait, an overlapping send), and a request that cannot have
   reached the server is not "still working".
   ────────────────────────────────────────────── */

import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { ApiError, type ConversationSnapshot, type SSEEvent } from "@eddi/core";
import { AgentConversation, SUBMISSION_KEY_MAX_AGE_MS, type TurnFailure } from "./agent-conversation";
import { errorBodyOf, STREAM_CODE_CLASSES } from "./turn-failure";
import type { AgentTransport, TurnOptions } from "./transport";

const ev = (type: string, data: unknown = ""): SSEEvent =>
  ({ type, data: typeof data === "string" ? data : JSON.stringify(data) }) as SSEEvent;
const reply = (text: string) => ({ output: [{ type: "text", text }] });
const done = (outputs: unknown[], state = "READY") => ev("done", { conversationState: state, conversationOutputs: outputs });

async function* events(...list: SSEEvent[]): AsyncGenerator<SSEEvent> {
  for (const e of list) yield e;
}
// eslint-disable-next-line require-yield
async function* throwing(err: unknown): AsyncGenerator<SSEEvent> {
  throw err;
}

function setup(streams: Array<() => AsyncIterable<SSEEvent>>, over: Partial<AgentTransport> = {}) {
  const keys: Array<string | undefined> = [];
  let call = 0;
  const transport = {
    mode: "conversation",
    start: vi.fn(async () => "c1"),
    read: vi.fn(async () => ({ conversationState: "READY", conversationOutputs: [] }) as unknown as ConversationSnapshot),
    stream: vi.fn((_id: string | null, _text: string, o: TurnOptions) => {
      keys.push(o.idempotencyKey);
      return (streams[Math.min(call++, streams.length - 1)] ?? (() => events()))();
    }),
    undo: vi.fn(async () => undefined),
    redo: vi.fn(async () => undefined),
    rerun: vi.fn(),
    cancel: vi.fn(),
    ...over,
  } as unknown as AgentTransport & { read: ReturnType<typeof vi.fn> };
  return { transport, keys };
}
async function opened(t: AgentTransport, options: Partial<ConstructorParameters<typeof AgentConversation>[0]> = {}) {
  const c = new AgentConversation({ transport: t, ...options });
  await c.open(false);
  return c;
}
const texts = (c: AgentConversation) => c.getSnapshot().messages.map((m) => m.content);

beforeEach(() => {
  vi.spyOn(console, "error").mockImplementation(() => {});
});
afterEach(() => {
  vi.useRealTimers();
  vi.restoreAllMocks();
  vi.unstubAllGlobals();
});

describe("a kept key never names a NEW message (M2)", () => {
  const unknownThenOk = () => [() => throwing(new ApiError(408, "", "t")), () => events(done([reply("ok")]))];

  it("resume, then the same words: a new key", async () => {
    const { transport, keys } = setup(unknownThenOk());
    const c = await opened(transport);
    await c.send("yes");
    transport.read.mockResolvedValue({ conversationState: "READY", conversationSteps: [], conversationOutputs: [] });
    await c.resume("c1");
    await c.send("yes");
    expect(keys[1]).not.toBe(keys[0]);
  });

  it("undo, then the same words: a new key", async () => {
    const { transport, keys } = setup(unknownThenOk());
    const c = await opened(transport);
    await c.send("yes");
    await c.undo();
    await c.send("yes");
    expect(keys[1]).not.toBe(keys[0]);
  });

  it("an undo or redo the server refused rewrote nothing: the same words keep the key", async () => {
    for (const move of ["undo", "redo"] as const) {
      const { transport, keys } = setup(unknownThenOk(), {
        [move]: vi.fn(async () => {
          throw new ApiError(409, "", "t");
        }),
      });
      const c = await opened(transport);
      await c.send("yes");
      await c[move]();
      await c.send("yes");
      expect(keys[1], move).toBe(keys[0]);
    }
  });

  it("an undo answer that lands after a resume does not take the new generation's pending key", async () => {
    for (const lands of ["accepted", "lost"] as const) {
      let answer!: () => void;
      const { transport, keys } = setup(unknownThenOk(), {
        undo: vi.fn(
          () =>
            new Promise<undefined>((resolve, reject) => {
              answer = () => (lands === "accepted" ? resolve(undefined) : reject(new TypeError("Failed to fetch")));
            }),
        ),
      });
      const c = await opened(transport);
      const undo = c.undo(); // in flight
      transport.read.mockResolvedValue({ conversationState: "READY", conversationSteps: [], conversationOutputs: [] });
      await c.resume("c1"); // the generation moves on
      await c.send("yes"); // outcome unknown: its key is kept for the retry
      answer();
      await undo;
      await c.send("yes");
      expect(keys.length, lands).toBe(2);
      expect(keys[1], lands).toBe(keys[0]);
    }
  });

  it("an undo or redo whose answer was lost may have rewritten the history: the same words get a new key", async () => {
    for (const move of ["undo", "redo"] as const) {
      const { transport, keys } = setup(unknownThenOk(), {
        [move]: vi.fn(async () => {
          throw new TypeError("Failed to fetch");
        }),
      });
      const c = await opened(transport);
      await c.send("yes");
      await c[move]();
      await c.send("yes");
      expect(keys[1], move).not.toBe(keys[0]);
    }
  });

  it("open (a new start) and a rerun also end the pending submission", async () => {
    for (const act of [(c: AgentConversation) => c.open(true), (c: AgentConversation) => c.retry()]) {
      const { transport, keys } = setup(unknownThenOk());
      const c = await opened(transport);
      await c.send("yes");
      await act(c);
      await c.send("yes");
      expect(keys[1]).not.toBe(keys[0]);
    }
  });

  it("the same words sent straight away still reuse the key (the retry it exists for)", async () => {
    const { transport, keys } = setup(unknownThenOk());
    const c = await opened(transport);
    await c.send("yes");
    await c.send("yes");
    expect(keys[1]).toBe(keys[0]);
  });

  it("past the age limit the key is not reused", async () => {
    vi.useFakeTimers({ toFake: ["Date"] });
    const { transport, keys } = setup(unknownThenOk());
    const c = await opened(transport);
    await c.send("yes");
    vi.setSystemTime(Date.now() + SUBMISSION_KEY_MAX_AGE_MS + 1);
    await c.send("yes");
    expect(keys[1]).not.toBe(keys[0]);
  });

  it("just inside the age limit it still is, and the limit sits below the backend's 600 s default", async () => {
    expect(SUBMISSION_KEY_MAX_AGE_MS).toBeLessThan(600_000);
    vi.useFakeTimers({ toFake: ["Date"] });
    const { transport, keys } = setup(unknownThenOk());
    const c = await opened(transport);
    await c.send("yes");
    vi.setSystemTime(Date.now() + SUBMISSION_KEY_MAX_AGE_MS - 1000);
    await c.send("yes");
    expect(keys[1]).toBe(keys[0]);
  });

  it("an unknown-outcome notice past the limit makes no safety promise", async () => {
    vi.useFakeTimers({ toFake: ["Date"] });
    let first = true;
    const { transport } = setup([
      () => {
        if (first) {
          first = false;
          vi.setSystemTime(Date.now() + SUBMISSION_KEY_MAX_AGE_MS + 1000); // a very long turn
        }
        return throwing(new ApiError(504, "", "t"));
      },
    ]);
    const c = await opened(transport);
    await c.send("yes");
    const last = texts(c).slice(-1)[0] ?? "";
    expect(last).toContain("already have answered it");
    expect(last).not.toContain("normally will not");
  });
});

describe("overlapping sends keep their own keys (M3)", () => {
  it("a first send finishing its post-stream read after a second started does not take the second's key", async () => {
    let releaseRead!: () => void;
    const slowRead = new Promise<void>((resolve) => (releaseRead = resolve));
    let reads = 0;
    const { transport, keys } = setup(
      [
        () => events(done([reply("one")])),
        () => throwing(new ApiError(408, "", "t")), // the second turn: outcome unknown
        () => events(done([reply("two")])),
      ],
      {
        // Only the first turn's post-stream read is slow.
        read: vi.fn(async () => {
          reads += 1;
          if (reads === 2) await slowRead;
          return { conversationState: "READY", conversationOutputs: [] } as unknown as ConversationSnapshot;
        }),
      },
    );
    const c = await opened(transport);
    const first = c.send("first");
    // `done` has lowered isProcessing; the read after it is still pending.
    await vi.waitFor(() => expect(c.getSnapshot().isProcessing).toBe(false));
    await c.send("second"); // ends unknown-outcome and keeps ITS key
    releaseRead();
    await first; // the first send's finally must not null the second's submission
    await c.send("second");
    expect(keys).toHaveLength(3);
    expect(keys[2]).toBe(keys[1]);
    expect(keys[1]).not.toBe(keys[0]);
  });
});

describe("a failure without a status", () => {
  const fail = (err: unknown, over: Partial<AgentTransport> = {}) => setup([() => throwing(err)], over);

  it("offline: not sent — the draft comes back", async () => {
    vi.stubGlobal("navigator", { onLine: false });
    const { transport } = fail(new TypeError("Failed to fetch"));
    const c = await opened(transport);
    await c.send("hello");
    expect(c.getSnapshot().restoreDraft).toBe("hello");
    expect(texts(c)).not.toContain("hello");
  });

  it("went offline after the send: outcome unknown, the message stays", async () => {
    const nav = { onLine: true };
    vi.stubGlobal("navigator", nav);
    const { transport } = setup([
      () => {
        nav.onLine = false;
        return throwing(new TypeError("Failed to fetch"));
      },
    ]);
    const c = await opened(transport);
    const result = await c.send("hello");
    expect(result.outcome).not.toBe("refused");
    expect(c.getSnapshot().restoreDraft).toBeFalsy();
    expect(texts(c)).toContain("hello");
  });

  it("network failure while online, cross-origin or not: outcome unknown, the message stays", async () => {
    const { transport } = fail(new TypeError("Failed to fetch"));
    const c = await opened(transport);
    await c.send("hello");
    expect(texts(c)).toContain("hello");
    expect(texts(c).slice(-1)[0]).toContain("No answer has arrived yet");
  });

  it("a plain Error from client code is a bug: failed, not 'still working'", async () => {
    const seen: TurnFailure[] = [];
    const { transport } = fail(new Error("undefined is not a function"));
    const c = await opened(transport, { presentFailure: (f) => (seen.push(f), false) });
    await c.send("hello");
    expect(seen[0]?.class).toBe("failed");
    expect(texts(c).join("|")).not.toContain("No answer has arrived yet");
  });
});

describe("a 409 on a retry whose first attempt still runs (S2, non-streaming too)", () => {
  it("keeps the message instead of withdrawing it", async () => {
    let call = 0;
    const say = vi.fn(async () => {
      call += 1;
      if (call === 1) throw new ApiError(408, "", "t");
      throw new ApiError(409, "busy", "t");
    });
    const { transport } = setup([], {
      stream: undefined,
      say,
      read: vi.fn(async () => ({ conversationState: "IN_PROGRESS", conversationOutputs: [] }) as unknown as ConversationSnapshot),
    });
    const c = await opened(transport, { streaming: false });
    await c.send("hello");
    await c.send("hello");
    expect(texts(c).filter((x) => x === "hello")).toHaveLength(2);
    expect(c.getSnapshot().restoreDraft).toBeNull();
    expect(texts(c).slice(-1)[0]).toContain("No answer has arrived yet");
  });
});

describe("a 409 on a retry whose first attempt was only refused", () => {
  it("is an ordinary refusal: the message is withdrawn, not reported as 'may still be working'", async () => {
    let state = "AWAITING_HUMAN";
    const say = vi.fn(async () => {
      throw new ApiError(409, "busy", "t");
    });
    const { transport } = setup([], {
      stream: undefined,
      say,
      read: vi.fn(async () => ({ conversationState: state, conversationOutputs: [] }) as unknown as ConversationSnapshot),
    });
    const c = await opened(transport, { streaming: false });
    await c.send("status?");
    // Refused at the pause; the reviewer then approves and the resumed turn runs.
    expect(c.getSnapshot().restoreDraft).toBe("status?");
    state = "IN_PROGRESS";
    await c.send("status?");
    expect(texts(c)).not.toContain("status?");
    expect(c.getSnapshot().restoreDraft).toBe("status?");
    expect(texts(c).join("|")).not.toContain("No answer has arrived yet");
  });
});

describe("the turn ran but was not saved (S3)", () => {
  it("maps the stream code, in the one table", () => {
    expect(STREAM_CODE_CLASSES.turn_not_stored).toBe("notStored");
  });

  it("reads code, retryable and reason from both error-body shapes", () => {
    expect(errorBodyOf({ body: JSON.stringify({ error: { code: "TURN_NOT_STORED", reason: "too_large", retryable: false } }) })).toEqual({
      code: "TURN_NOT_STORED",
      retryable: false,
      reason: "too_large",
    });
    expect(errorBodyOf({ body: { error: "x", message: "m", code: "turn_not_stored" } }).code).toBe("turn_not_stored");
    expect(errorBodyOf(new Error("no body"))).toEqual({ code: null, retryable: null, reason: null });
  });

  it.each([409, 422, 503, 507])("HTTP %i with TURN_NOT_STORED: the message stays, the notice says the reply was not saved", async (status) => {
    const err = Object.assign(new ApiError(status, "", "t"), {
      body: JSON.stringify({ error: { code: "TURN_NOT_STORED", retryable: status !== 507 } }),
    });
    const seen: TurnFailure[] = [];
    const { transport } = setup([() => throwing(err)]);
    const c = await opened(transport, { presentFailure: (f) => (seen.push(f), false) });
    await c.send("hello");
    expect(seen[0]?.class).toBe("notStored");
    expect(c.getSnapshot().restoreDraft).toBeNull();
    expect(texts(c)).toContain("hello");
    const notice = texts(c).slice(-1)[0] ?? "";
    expect(notice).toContain("could not be saved");
    expect(notice.includes("new conversation")).toBe(status === 507);
    expect(notice.includes("runs the turn again")).toBe(status !== 507);
  });

  it("stream error `turn_not_stored`: the same, and an unknown code stays what it was", async () => {
    const frame = (code: string, retryable = true) => ev("error", { message: "m", code, reason: "conflict", retryable });
    const { transport } = setup([() => events(frame("turn_not_stored"))]);
    const c = await opened(transport);
    await c.send("hello");
    expect(texts(c)).toContain("hello");
    expect(texts(c).slice(-1)[0]).toContain("could not be saved");

    const seen: TurnFailure[] = [];
    const { transport: t2 } = setup([() => events(frame("a_future_code"))]);
    const d = await opened(t2, { presentFailure: (f) => (seen.push(f), true) });
    await d.send("q");
    expect(seen[0]?.class).toBe("failed");
  });
});

describe("no notice for a turn that did produce something (S4)", () => {
  it.each([
    ["quick replies only", [{ output: [], quickReplies: [{ value: "Yes" }] }]],
    ["a button", [{ output: [{ type: "button", label: "Go", onPress: "x" }] }]],
    ["an image", [{ output: [{ type: "image", uri: "https://example.test/a.png" }] }]],
  ])("%s is a reply, not 'no answer'", async (_name, outputs) => {
    const { transport } = setup([() => events(done(outputs))]);
    const c = await opened(transport);
    await c.send("q");
    expect(texts(c).join("|")).not.toContain("without giving an answer");
  });

  it("a truly empty turn still says so", async () => {
    const { transport } = setup([() => events(done([]))]);
    const c = await opened(transport);
    await c.send("q");
    expect(texts(c).slice(-1)[0]).toContain("without giving an answer");
  });

  it("a final text that is the streamed one without its reasoning block is not 'revised'", async () => {
    const { transport } = setup([
      () => events(ev("token", "<think>working it out</think>The answer is 42, as asked."), done([reply("The answer is 42")])),
    ]);
    const c = await opened(transport);
    await c.send("q");
    expect(texts(c).join("|")).not.toContain("differs from the preview");
  });

  it("a different, shorter final text is noted neutrally", async () => {
    const { transport } = setup([() => events(ev("token", "A long answer that the validator replaced"), done([reply("Fallback")]))]);
    const c = await opened(transport);
    await c.send("q");
    expect(texts(c).slice(-1)[0]).toContain("differs from the preview");
  });
});

describe("the backend's turn_not_stored contract, by status and reason", () => {
  const err = (status: number, code: string, reason: string | null, retryable: boolean | null) =>
    Object.assign(new ApiError(status, "", "t"), {
      body: JSON.stringify({ error: { code, ...(reason ? { reason } : {}), ...(retryable === null ? {} : { retryable }) } }),
    });

  // [name, status, code, reason, retryable, expected class, extra check]
  const rows: Array<[string, number, string, string | null, boolean | null, string]> = [
    ["507 ran, not saved, the conversation is full", 507, "TURN_NOT_STORED", "conversation_too_large", false, "notStored"],
    ["507 refused at admission, nothing ran", 507, "CONVERSATION_TOO_LARGE", null, null, "notAccepted"],
    ["422 ran, data rejected, not retryable", 422, "TURN_NOT_STORED", "data_rejected", false, "notStored"],
    ["409 conflict: ran on a stale view", 409, "TURN_NOT_STORED", "conflict", true, "notStored"],
    ["409 fenced: lost its lease", 409, "TURN_NOT_STORED", "fenced", true, "notStored"],
    ["410 conversation_ended", 410, "TURN_NOT_STORED", "conversation_ended", null, "ended"],
    ["503 store_failure", 503, "TURN_NOT_STORED", "store_failure", null, "unknownOutcome"],
    ["503 outcome_unknown", 503, "TURN_NOT_STORED", "outcome_unknown", null, "unknownOutcome"],
    ["503 with a reason this client does not know", 503, "TURN_NOT_STORED", "a_future_reason", null, "unknownOutcome"],
  ];

  it.each(rows)("REST %s -> %s", async (_name, status, code, reason, retryable, expected) => {
    const seen: TurnFailure[] = [];
    const { transport } = setup([() => throwing(err(status, code, reason, retryable))], {
      read: vi.fn(async () => ({ conversationState: "READY", conversationOutputs: [] }) as unknown as ConversationSnapshot),
    });
    const c = await opened(transport, { presentFailure: (f) => (seen.push(f), false) });
    await c.send("hello");
    expect(seen[0]?.class).toBe(expected);
    const keeps = expected === "notStored" || expected === "unknownOutcome";
    expect(texts(c).includes("hello")).toBe(keeps); // the message stays when the turn ran or may have run
    if (expected === "notAccepted") expect(c.getSnapshot().restoreDraft).toBe("hello");
    if (expected === "ended") expect(c.getSnapshot().conversationState).toBe("ENDED");
  });

  it("the notices say the right next step", async () => {
    const last = async (status: number, code: string, reason: string | null, retryable: boolean | null) => {
      const { transport } = setup([() => throwing(err(status, code, reason, retryable))]);
      const c = await opened(transport);
      await c.send("hello");
      return texts(c).slice(-1)[0] ?? "";
    };
    expect(await last(507, "TURN_NOT_STORED", "conversation_too_large", false)).toContain("conversation is full");
    expect(await last(507, "CONVERSATION_TOO_LARGE", null, null)).toContain("this conversation is full");
    expect(await last(422, "TURN_NOT_STORED", "data_rejected", false)).toContain("will not help");
    expect(await last(409, "TURN_NOT_STORED", "conflict", true)).toContain("Reload the conversation");
    expect(await last(503, "TURN_NOT_STORED", "store_failure", null)).toContain("No answer has arrived yet");
  });

  it("stream: the same reasons on the error frame; conversation_too_large before the turn ran hands the draft back", async () => {
    const frame = (code: string, reason: string | null, retryable: boolean | null) =>
      ev("error", { message: "m", code, ...(reason ? { reason } : {}), ...(retryable === null ? {} : { retryable }) });
    const cases: Array<[string, string | null, boolean | null, string]> = [
      ["turn_not_stored", "conversation_too_large", false, "notStored"],
      ["turn_not_stored", "data_rejected", false, "notStored"],
      ["turn_not_stored", "conflict", true, "notStored"],
      ["turn_not_stored", "conversation_ended", null, "ended"],
      ["turn_not_stored", "store_failure", null, "unknownOutcome"],
      ["turn_not_stored", "outcome_unknown", null, "unknownOutcome"],
      ["conversation_too_large", null, null, "notAccepted"],
    ];
    for (const [code, reason, retryable, expected] of cases) {
      const seen: TurnFailure[] = [];
      const { transport } = setup([() => events(frame(code, reason, retryable))]);
      const c = await opened(transport, { presentFailure: (f) => (seen.push(f), true) });
      await c.send("hello");
      expect(seen[0]?.class, `${code}/${reason}`).toBe(expected);
    }
    // Without a host: the admission refusal gives the draft back and says the conversation is full.
    const { transport } = setup([() => events(frame("conversation_too_large", null, null))]);
    const c = await opened(transport);
    await c.send("hello");
    expect(c.getSnapshot().restoreDraft).toBe("hello");
    expect(texts(c).slice(-1)[0]).toContain("this conversation is full");
  });

  it("with none of these codes the behaviour is exactly as before", async () => {
    const { transport } = setup([() => throwing(err(503, "capacity_exceeded", null, null))]);
    const seen: TurnFailure[] = [];
    const c = await opened(transport, { presentFailure: (f) => (seen.push(f), false) });
    await c.send("hello");
    expect(seen[0]?.class).toBe("notAccepted"); // a plain 503, as before
    expect(c.getSnapshot().restoreDraft).toBe("hello");
  });
});

describe("a key lives exactly as long as the outcome is unsettled", () => {
  it("the same words sent while a finished turn's post-stream read runs get a new key", async () => {
    let releaseRead!: () => void;
    const slowRead = new Promise<void>((resolve) => (releaseRead = resolve));
    let reads = 0;
    const { transport, keys } = setup([() => events(done([reply("one")])), () => events(done([reply("two")]))], {
      read: vi.fn(async () => {
        reads += 1;
        if (reads === 2) await slowRead; // the first turn's post-stream read
        return { conversationState: "READY", conversationOutputs: [] } as unknown as ConversationSnapshot;
      }),
    });
    const c = await opened(transport);
    const first = c.send("yes");
    await vi.waitFor(() => expect(c.getSnapshot().isProcessing).toBe(false));
    // The composer is released: this is a new message, not a retry of the first.
    await c.send("yes");
    releaseRead();
    await first;
    expect(keys).toHaveLength(2);
    expect(keys[1]).not.toBe(keys[0]);
  });

  it("a stream error whose outcome is unknown (turn_not_stored, store_failure) keeps the key for the retry", async () => {
    const { transport, keys } = setup([
      () => events(ev("error", { message: "store down", code: "turn_not_stored", reason: "store_failure" })),
      () => events(done([reply("stored after all")])),
    ]);
    const c = await opened(transport, { presentFailure: async () => true });
    await c.send("yes");
    await c.send("yes");
    expect(keys[1]).toBe(keys[0]);
  });

  it("without a host (the controller's own notices) the unknown-outcome stream error keeps the key too", async () => {
    const { transport, keys } = setup([
      () => events(ev("error", { message: "store down", code: "turn_not_stored", reason: "store_failure" })),
      () => events(done([reply("stored after all")])),
    ]);
    const c = await opened(transport);
    await c.send("yes");
    expect(texts(c).slice(-1)[0] ?? "").toContain("normally will not");
    await c.send("yes");
    expect(keys[1]).toBe(keys[0]);
  });

  it("a stream error that settled the turn (no code, it failed) does not keep it", async () => {
    const { transport, keys } = setup([
      () => events(ev("token", "half"), ev("error", { message: "upstream died" })),
      () => events(done([reply("ok")])),
    ]);
    const c = await opened(transport, { presentFailure: async () => true });
    await c.send("yes");
    await c.send("yes");
    expect(keys[1]).not.toBe(keys[0]);
  });
});

describe("a turn sent without its key is never promised a safe resend", () => {
  it("the unknown-outcome notice asks to look first when the transport sends no key", async () => {
    const { transport } = setup([() => throwing(new ApiError(504, "", "t"))], { sendsIdempotencyKeys: () => false });
    const c = await opened(transport);
    await c.send("yes");
    const last = texts(c).slice(-1)[0] ?? "";
    expect(last).toContain("already have answered it");
    expect(last).not.toContain("normally will not");
  });

  it("the streamed unknown-outcome notice does too", async () => {
    const { transport } = setup(
      [() => events(ev("error", { message: "store down", code: "turn_not_stored", reason: "store_failure" }))],
      { sendsIdempotencyKeys: () => false },
    );
    const c = await opened(transport);
    await c.send("yes");
    const last = texts(c).slice(-1)[0] ?? "";
    expect(last).toContain("already have answered it");
  });

  it("with the key sent, the notice keeps its promise", async () => {
    const { transport } = setup([() => throwing(new ApiError(504, "", "t"))], { sendsIdempotencyKeys: () => true });
    const c = await opened(transport);
    await c.send("yes");
    expect(texts(c).slice(-1)[0] ?? "").toContain("normally will not");
  });
});

describe("a non-streamed turn that answers nothing says so", () => {
  const sayOnly = (snapshot: unknown) =>
    setup([], { stream: undefined, say: vi.fn(async () => snapshot as Partial<ConversationSnapshot>) });

  it("READY with no output gets the empty-turn notice", async () => {
    const { transport } = sayOnly({ conversationState: "READY", conversationOutputs: [] });
    const c = await opened(transport, { streaming: false });
    await c.send("hello");
    expect(texts(c).slice(-1)[0]).toContain("finished without giving an answer");
  });

  it("quick replies alone are an answer", async () => {
    const { transport } = sayOnly({
      conversationState: "READY",
      conversationOutputs: [{ quickReplies: [{ value: "Yes", expressions: "yes" }] }],
    });
    const c = await opened(transport, { streaming: false });
    await c.send("hello");
    expect(texts(c).join("\n")).not.toContain("finished without giving an answer");
  });

  it("a reply is not followed by the notice, and neither is a pause", async () => {
    for (const snapshot of [
      { conversationState: "READY", conversationOutputs: [reply("hi")] },
      { conversationState: "AWAITING_HUMAN", conversationOutputs: [] },
    ]) {
      const { transport } = sayOnly(snapshot);
      const c = await opened(transport, { streaming: false });
      await c.send("hello");
      expect(texts(c).join("\n")).not.toContain("finished without giving an answer");
    }
  });
});
