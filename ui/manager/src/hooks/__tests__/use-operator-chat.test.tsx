import { describe, it, expect, vi, beforeEach, afterEach } from "vitest";
import { renderHook, act } from "@testing-library/react";
import type { SSEEvent } from "@eddi/app-kit/lib/api/chat";
import type { SimpleConversationMemorySnapshot } from "@eddi/app-kit/lib/api/conversations";

/**
 * Drives the streaming and polling paths with fixtures each test controls via
 * the hoisted `h` state, mirroring the pattern in
 * `use-chat-sse-handling.test.tsx`.
 */
const h = vi.hoisted(() => ({
  frames: [] as Array<{ type: string; data: string }>,
  sendError: null as { status: number; message: string } | null,
  /** InputData bodies handed to sendMessageStreaming, in call order. */
  sentInputs: [] as Array<{ input: string; context?: Record<string, unknown> }>,
  conversationLogs: [] as Array<Partial<SimpleConversationMemorySnapshot>>,
  /**
   * Reads with `returnDetailed` — the receipt's baseline/post reads. Their own
   * queue with a benign empty default (they are best-effort in production, and
   * a strict FIFO here would make every resolveApproval test enumerate reads
   * it does not care about), so `conversationLogs` keeps policing the polls.
   */
  detailedLogs: [] as Array<Partial<SimpleConversationMemorySnapshot>>,
  resumeCalls: [] as Array<{ conversationId: string; decision: unknown }>,
  /** Runs inside a conversation-log read, before it resolves — lets a test act
   *  while the read is genuinely in flight. */
  duringLogRead: null as null | (() => void),
  /** Same, for the DETAILED (baseline/receipt) reads. */
  duringDetailedRead: null as null | (() => void),
  /** Runs after each yielded SSE frame — lets a test act mid-stream, e.g. to
   *  reset() a turn that is still being received. */
  duringStream: null as null | (() => void),
}));

vi.mock("@eddi/app-kit/lib/api/chat", async (importOriginal) => {
  const actual = await importOriginal<typeof import("@eddi/app-kit/lib/api/chat")>();
  return {
    ...actual,
    startConversation: vi.fn(async () => "conv-1"),
    sendMessageStreaming: async function* (
      _env: string,
      _agent: string,
      _conv: string,
      inputData: { input: string; context?: Record<string, unknown> },
    ) {
      h.sentInputs.push(inputData);
      if (h.sendError) throw h.sendError;
      for (const frame of h.frames) {
        yield frame as SSEEvent;
        h.duringStream?.();
      }
    },
  };
});

vi.mock("@eddi/app-kit/lib/api/conversations", async (importOriginal) => {
  const actual = await importOriginal<typeof import("@eddi/app-kit/lib/api/conversations")>();
  return {
    ...actual,
    getSimpleConversationLog: vi.fn(async (_conv: string, returnDetailed?: boolean) => {
      // A read that never resolves — models a history pick whose hydration is
      // still in flight while other work completes (the slow-selection race).
      if (_conv === "conv-slow") await new Promise(() => {});
      if (returnDetailed) {
        // `duringLogRead` deliberately does NOT fire here: it exists so tests
        // can act during a POLL read, and the best-effort receipt reads would
        // otherwise steal that trigger. Detailed reads have their own hook.
        h.duringDetailedRead?.();
        return (h.detailedLogs.shift() ?? {}) as SimpleConversationMemorySnapshot;
      }
      const next = h.conversationLogs.shift();
      if (!next) throw new Error("test bug: ran out of mocked conversation logs");
      h.duringLogRead?.();
      return next as SimpleConversationMemorySnapshot;
    }),
  };
});

vi.mock("@eddi/app-kit/lib/api/hitl", async (importOriginal) => {
  const actual = await importOriginal<typeof import("@eddi/app-kit/lib/api/hitl")>();
  return {
    ...actual,
    resumeConversation: vi.fn(async (conversationId: string, decision: unknown) => {
      h.resumeCalls.push({ conversationId, decision });
    }),
  };
});

import { useOperatorChat, useOperatorChatStore } from "../use-operator-chat";
import type { OperatorConfig } from "@/lib/api/operator";

function config(): OperatorConfig {
  return {
    enabled: true,
    agentId: "agent-1",
    version: 1,
    environment: "production",
    provider: "anthropic",
    model: "claude-sonnet-4-6",
    credentialKey: null,
    scope: "read_only",
    authMode: "caller-identity",
    promptBody: "Do the thing.",
  };
}

function textOutput(text: string) {
  return { output: [{ type: "text", text }] };
}

beforeEach(() => {
  h.frames = [];
  h.sendError = null;
  h.sentInputs = [];
  h.conversationLogs = [];
  h.detailedLogs = [];
  h.resumeCalls = [];
  h.duringDetailedRead = null;
  h.duringLogRead = null;
  h.duringStream = null;
  sessionStorage.clear();
  // The hook is now a thin wrapper around a module-level store, shared across
  // however many components mount it — including across these tests, which
  // used to get a fresh useState per renderHook call for free. reset() (the
  // real production action, not a raw setState) aborts any leftover in-flight
  // controllers and clears every field, same as a genuinely fresh mount would.
  useOperatorChatStore.getState().reset();
});

describe("pause detection from the streamed done event", () => {
  it("flags isPaused and backfills the placeholder from the pending message", async () => {
    h.frames = [
      {
        type: "done",
        data: JSON.stringify({
          conversationState: "AWAITING_HUMAN",
          conversationOutputs: [textOutput("Waiting on a reviewer…")],
        }),
      },
    ];

    const { result } = renderHook(() => useOperatorChat(config()));
    await act(async () => {
      await result.current.send("create an agent");
    });

    expect(result.current.isPaused).toBe(true);
    // Null from the snapshot ON PURPOSE: the simple snapshot never carries a
    // reason on the wire; the rendered reason overlays from approval-status.
    expect(result.current.pauseReason).toBeNull();
    const agentMessage = result.current.messages.find((m) => m.role === "agent");
    expect(agentMessage?.content).toBe("Waiting on a reviewer…");
  });

  it("does not flag a pause for an ordinary READY turn", async () => {
    h.frames = [
      { type: "token", data: "Hello" },
      { type: "done", data: JSON.stringify({ conversationState: "READY" }) },
    ];

    const { result } = renderHook(() => useOperatorChat(config()));
    await act(async () => {
      await result.current.send("hi");
    });

    expect(result.current.isPaused).toBe(false);
    expect(result.current.pauseReason).toBeNull();
  });

  it("tolerates a non-JSON done payload without throwing", async () => {
    h.frames = [{ type: "done", data: "not json" }];
    const { result } = renderHook(() => useOperatorChat(config()));
    await act(async () => {
      await result.current.send("hi");
    });
    expect(result.current.isPaused).toBe(false);
    expect(result.current.error).toBeNull();
  });
});

describe("a send rejected 409 while already paused", () => {
  it("is treated as a pause, not an error, and drops the unsent optimistic bubbles", async () => {
    h.sendError = { status: 409, message: "Conflict" };

    const { result } = renderHook(() => useOperatorChat(config()));
    const messagesBefore = result.current.messages.length;
    await act(async () => {
      await result.current.send("are you still there?");
    });

    expect(result.current.isPaused).toBe(true);
    expect(result.current.error).toBeNull();
    // Neither the optimistic user message nor the empty agent placeholder
    // survive — the backend never received either.
    expect(result.current.messages.length).toBe(messagesBefore);
  });

  it("clears a stale resolveError, so the new card is not shown under an old failure", async () => {
    // A failed decision leaves resolveError set on purpose (the admin can try
    // again). But once a NEW pause arrives, that error describes a decision
    // nobody is still waiting on — the streamed pause path clears it, and this
    // one has to match or the banner reads as though the fresh card had failed.
    h.frames = [
      {
        type: "done",
        data: JSON.stringify({
          conversationState: "AWAITING_HUMAN",
          hitlPausedAt: "2026-08-01T10:00:00Z",
          conversationOutputs: [textOutput("Pending…")],
        }),
      },
    ];
    const { result } = renderHook(() => useOperatorChat(config()));
    await act(async () => {
      await result.current.send("do a thing");
    });

    const { resumeConversation } = await import("@eddi/app-kit/lib/api/hitl");
    vi.mocked(resumeConversation).mockRejectedValueOnce({ status: 500, message: "backend exploded" });
    await act(async () => {
      await result.current.resolveApproval("APPROVED");
    });
    expect(result.current.resolveError).toBeTruthy();

    h.sendError = { status: 409, message: "Conflict" };
    h.conversationLogs = [{ conversationState: "AWAITING_HUMAN" }];
    await act(async () => {
      await result.current.send("try again");
    });

    expect(result.current.isPaused).toBe(true);
    expect(result.current.resolveError).toBeNull();
  });

  it("still surfaces a non-409 error normally", async () => {
    h.sendError = { status: 500, message: "boom" };
    const { result } = renderHook(() => useOperatorChat(config()));
    await act(async () => {
      await result.current.send("hi");
    });
    expect(result.current.isPaused).toBe(false);
    expect(result.current.error).toContain("boom");
  });

  it("re-syncs the pause when the stream reports awaiting_approval", async () => {
    // The same rejection can arrive on the OTHER channel: the SSE stream opens
    // before ConversationService re-checks the state, so the refusal lands as
    // an error EVENT on a 200 stream, not a 409 status. Before the backend
    // typed it, this surfaced as a raw
    // {"message":"Internal server error","correlationId":…} blob over a live
    // approval — observed live, input enabled, banner gone.
    h.frames = [
      {
        type: "error",
        data: JSON.stringify({
          message:
            "Conversation is awaiting human approval — a reviewer must resolve it via POST /agents/conv-1/resume (or cancel) before new input is accepted",
          code: "awaiting_approval",
        }),
      },
    ];
    const pendingAsk =
      "I need your approval before I can run startConversation. You will receive the result once a reviewer decides. (approval 2 this turn)";
    h.conversationLogs = [
      {
        conversationState: "AWAITING_HUMAN",
        hitlPausedAt: "2026-08-01T12:00:00Z",
        conversationOutputs: [textOutput(pendingAsk)],
      },
    ];

    const { result } = renderHook(() => useOperatorChat(config()));
    await act(async () => {
      await result.current.send("did it work?");
    });

    expect(result.current.isPaused).toBe(true);
    expect(result.current.error).toBeNull();
    // The unsent optimistic bubbles are dropped; the pending ask is back-filled
    // so the banner has a request to point at.
    expect(result.current.messages.map((m) => [m.role, m.content])).toEqual([
      ["agent", pendingAsk],
    ]);
    expect(result.current.pausedPlaceholderId).toBe(result.current.messages[0]?.id);
  });

  it("does not duplicate the ask when it is already on screen", async () => {
    // The normal shape once the settle-poll fix lands: the pause rendered when
    // it happened, and this send merely raced the decision. The back-fill must
    // recognise its own text.
    const pendingAsk = "I need your approval before I can run setupAgent.";
    h.frames = [
      {
        type: "done",
        data: JSON.stringify({
          conversationState: "AWAITING_HUMAN",
          hitlPausedAt: "2026-08-01T12:00:00Z",
          conversationOutputs: [textOutput(pendingAsk)],
        }),
      },
    ];
    const { result } = renderHook(() => useOperatorChat(config()));
    await act(async () => {
      await result.current.send("create the agent");
    });
    expect(result.current.messages.map((m) => m.content)).toEqual([
      "create the agent",
      pendingAsk,
    ]);

    // A raced second send, rejected over the stream.
    h.frames = [
      {
        type: "error",
        data: JSON.stringify({ message: "Conversation is awaiting human approval", code: "awaiting_approval" }),
      },
    ];
    h.conversationLogs = [
      {
        conversationState: "AWAITING_HUMAN",
        hitlPausedAt: "2026-08-01T12:00:00Z",
        conversationOutputs: [textOutput(pendingAsk)],
      },
    ];
    await act(async () => {
      await result.current.send("did it work?");
    });

    expect(result.current.isPaused).toBe(true);
    // Unchanged: no duplicate ask, no surviving optimistic bubbles.
    expect(result.current.messages.map((m) => m.content)).toEqual([
      "create the agent",
      pendingAsk,
    ]);
  });

  it("renders an error event's message, never its raw JSON envelope", async () => {
    h.frames = [
      {
        type: "error",
        data: JSON.stringify({ message: "Internal server error", correlationId: "abc-123" }),
      },
    ];
    const { result } = renderHook(() => useOperatorChat(config()));
    await act(async () => {
      await result.current.send("hi");
    });

    expect(result.current.error).toBe("Internal server error");
    expect(result.current.error).not.toContain("correlationId");
    expect(result.current.isPaused).toBe(false);
  });
});

describe("resolveApproval — reconciling the resumed turn", () => {
  /**
   * Pauses the hook via a streamed done event, returning its result handle.
   *
   * The snapshot carries exactly ONE conversationOutput, which is what the
   * backend actually sends: `/stream` defaults `returnCurrentStepOnly` to true
   * and the hook passes it explicitly on every `getSimpleConversationLog` call,
   * and `ConversationMemoryUtilities` collapses conversationOutputs to
   * `List.of(getLast())` in that mode. A fixture with two outputs at the TOP
   * level would be testing a response shape the API cannot produce (several
   * parts *within* the one output is a different thing, and is real).
   */
  async function pausedHook() {
    h.frames = [
      {
        type: "done",
        data: JSON.stringify({
          conversationState: "AWAITING_HUMAN",
          hitlPausedAt: "2026-08-01T10:00:00Z",
          conversationOutputs: [textOutput("Waiting on a reviewer…")],
        }),
      },
    ];
    const rendered = renderHook(() => useOperatorChat(config()));
    await act(async () => {
      await rendered.result.current.send("do a thing");
    });
    expect(rendered.result.current.isPaused).toBe(true);
    return rendered;
  }

  it("reads ask → decision → answer, with the ask bubble kept", async () => {
    // The ask ("I need your approval…") must NOT be overwritten by the answer:
    // that put the decision rule above the very message it was answering,
    // reading as approval of a request that had not been made yet.
    const { result } = await pausedHook();
    h.conversationLogs = [
      { conversationState: "READY", conversationOutputs: [textOutput("Done — the agent was created.")] },
    ];

    await act(async () => {
      await result.current.resolveApproval("APPROVED", undefined, { "call-1": { verdict: "APPROVED" } });
    });

    expect(result.current.isPaused).toBe(false);
    expect(h.resumeCalls).toEqual([
      {
        conversationId: "conv-1",
        decision: {
          verdict: "APPROVED",
          note: undefined,
          toolDecisions: { "call-1": { verdict: "APPROVED" } },
          // Bound to the pause on screen: its start (hitlPausedAt) in epoch ms.
          pauseId: String(Date.parse("2026-08-01T10:00:00Z")),
        },
      },
    ]);
    expect(result.current.messages.map((m) => [m.role, m.content])).toEqual([
      ["user", "do a thing"],
      ["agent", "Waiting on a reviewer…"],
      ["system", "You approved this request."],
      ["agent", "Done — the agent was created."],
    ]);
  });

  it("keys the approval status to the pause that is paused NOW after the card says the pause changed", async () => {
    // Shown pause: 10:00. By the time of the decision the conversation is paused on a different one (10:05).
    const { result } = await pausedHook();
    // The baseline (detailed) read the hook makes right before the resume.
    h.detailedLogs = [{ conversationState: "AWAITING_HUMAN", hitlPausedAt: "2026-08-01T10:05:00Z" }];

    await act(async () => {
      await result.current.resolveApproval("APPROVED");
    });

    expect(h.resumeCalls).toEqual([]); // nothing was submitted for a pause nobody reviewed
    expect(result.current.resolveError).toBeTruthy();
    expect(result.current.isPaused).toBe(true);
    // Without this the approval page keeps its status keyed to 10:00 and the new pause stays hidden.
    expect(useOperatorChatStore.getState().decidedPausedAt).toBe("2026-08-01T10:05:00Z");
  });

  it("keeps the ask bubble's message id, so its pipeline trace stays attached", async () => {
    const { result } = await pausedHook();
    const placeholderId = result.current.messages.find((m) => m.role === "agent")?.id;
    h.conversationLogs = [
      { conversationState: "READY", conversationOutputs: [textOutput("Done.")] },
    ];

    await act(async () => {
      await result.current.resolveApproval("APPROVED");
    });

    // The ask keeps its id — tracesByMessageId is keyed by it, and the trace
    // belongs to the very turn that paused.
    const askMessage = result.current.messages.find((m) => m.role === "agent");
    expect(askMessage?.id).toBe(placeholderId);
    expect(askMessage?.content).toBe("Waiting on a reviewer…");
  });

  it("stays paused when the resumed turn pauses AGAIN on a new batch", async () => {
    // The plan's own agent-creation flow is ~3 approval cards in a row, and the
    // backend permits maxPausesPerTurn (default 3). Waiting for the state to
    // clear would spin to the timeout on a conversation working as intended, so
    // a pause with a DIFFERENT hitlPausedAt counts as settled and becomes the
    // next card.
    const { result } = await pausedHook();
    h.conversationLogs = [
      {
        conversationState: "AWAITING_HUMAN",
        hitlPausedAt: "2026-08-01T10:05:00Z",
        conversationOutputs: [textOutput("Now waiting on batch two…")],
      },
    ];

    await act(async () => {
      await result.current.resolveApproval("APPROVED");
    });

    expect(result.current.isPaused).toBe(true);
    // Null from the snapshot ON PURPOSE: the simple snapshot never carries a
    // reason on the wire; the rendered reason overlays from approval-status.
    expect(result.current.pauseReason).toBeNull();
    expect(result.current.resolveError).toBeNull();
    expect(result.current.isResolvingPause).toBe(false);
    const agentMessages = result.current.messages.filter((m) => m.role === "agent");
    // The first ask stays; the new pending message follows the decision.
    expect(agentMessages.map((m) => m.content)).toEqual([
      "Waiting on a reviewer…",
      "Now waiting on batch two…",
    ]);
  });

  it("discards the resumed turn when the conversation was reset while polling", async () => {
    // `pollUntilSettled` can only see an abort between polls — the reads
    // themselves take no signal — so clearing the chat mid-read leaves this
    // continuation running against a conversation the user has thrown away.
    // Writing its answer into the emptied transcript would resurrect a
    // conversation that no longer exists, complete with its pause.
    const { result } = await pausedHook();
    h.conversationLogs = [
      { conversationState: "READY", conversationOutputs: [textOutput("Answer nobody is waiting for.")] },
    ];
    h.duringLogRead = () => result.current.reset();

    await act(async () => {
      await result.current.resolveApproval("APPROVED");
    });

    expect(result.current.messages).toHaveLength(0);
    expect(result.current.isPaused).toBe(false);
    expect(result.current.conversationId).toBeNull();
  });

  it("tracks the LAST bubble of a multi-part re-pause as the next ask", async () => {
    // A pending message that renders as several bubbles still has exactly one
    // tail. Anchoring on its head would make the next decision read after the
    // opening line instead of after the ask it actually answers.
    const { result } = await pausedHook();
    h.conversationLogs = [
      {
        conversationState: "AWAITING_HUMAN",
        hitlPausedAt: "2026-08-01T10:05:00Z",
        conversationOutputs: [
          { output: [{ type: "text", text: "Part one." }, { type: "text", text: "Part two." }] },
        ],
      },
    ];
    await act(async () => {
      await result.current.resolveApproval("APPROVED");
    });
    // Conversation turns only — a decision also records a "system" entry now,
    // which is a transcript fact rather than something anyone said.
    expect(
      result.current.messages.filter((m) => m.role !== "system").map((m) => m.content),
    ).toEqual(["do a thing", "Waiting on a reviewer…", "Part one.", "Part two."]);

    h.conversationLogs = [
      { conversationState: "READY", conversationOutputs: [textOutput("Final answer.")] },
    ];
    await act(async () => {
      await result.current.resolveApproval("APPROVED");
    });

    // The second decision reads after "Part two." (the tail of the second ask),
    // and the final answer follows it — every earlier turn kept intact.
    expect(
      result.current.messages.filter((m) => m.role !== "system").map((m) => m.content),
    ).toEqual(["do a thing", "Waiting on a reviewer…", "Part one.", "Part two.", "Final answer."]);
    const systemIndexes = result.current.messages
      .map((m, i) => (m.role === "system" ? i : -1))
      .filter((i) => i >= 0);
    const secondDecisionIdx = systemIndexes[systemIndexes.length - 1]!;
    const partTwoIdx = result.current.messages.findIndex((m) => m.content === "Part two.");
    expect(secondDecisionIdx).toBe(partTwoIdx + 1);
  });

  it("renders every part when the resumed step emits several outputs", async () => {
    const { result } = await pausedHook();
    h.conversationLogs = [
      {
        conversationState: "READY",
        conversationOutputs: [{ output: [{ type: "text", text: "First." }, { type: "text", text: "Second." }] }],
      },
    ];

    await act(async () => {
      await result.current.resolveApproval("APPROVED");
    });

    const agentMessages = result.current.messages.filter((m) => m.role === "agent");
    expect(agentMessages.map((m) => m.content)).toEqual([
      "Waiting on a reviewer…",
      "First.",
      "Second.",
    ]);
  });

  it("APPENDS rather than replacing when the pause came from a 409 (no placeholder of ours)", async () => {
    // After a reload onto an already-paused conversation, the optimistic
    // bubbles were dropped — there is nothing to replace, so replacing "the
    // last agent message" would clobber an unrelated earlier answer.
    h.sendError = { status: 409, message: "Conflict" };
    h.conversationLogs = [{ conversationState: "AWAITING_HUMAN" }];
    const { result } = renderHook(() => useOperatorChat(config()));
    await act(async () => {
      await result.current.send("are you still there?");
    });
    expect(result.current.isPaused).toBe(true);
    expect(result.current.messages).toHaveLength(0);

    h.conversationLogs = [
      { conversationState: "READY", conversationOutputs: [textOutput("Resumed and done.")] },
    ];
    await act(async () => {
      await result.current.resolveApproval("APPROVED");
    });

    const agentMessages = result.current.messages.filter((m) => m.role === "agent");
    expect(agentMessages).toHaveLength(1);
    expect(agentMessages[0]?.content).toBe("Resumed and done.");
  });

  it("reads the pause reason on a 409, so the banner is not blank", async () => {
    h.sendError = { status: 409, message: "Conflict" };
    h.conversationLogs = [
      { conversationState: "AWAITING_HUMAN" },
    ];
    const { result } = renderHook(() => useOperatorChat(config()));
    await act(async () => {
      await result.current.send("hi");
    });
    // Null from the snapshot ON PURPOSE: the simple snapshot never carries a
    // reason on the wire; the rendered reason overlays from approval-status.
    expect(result.current.pauseReason).toBeNull();
  });

  it("never submits a decision for a conversation reset during the baseline read", async () => {
    // The baseline read is a suspension point that did not exist when the
    // resume was the first await. A reset() landing inside it means the user
    // has discarded the conversation — submitting the decision anyway would
    // approve it at the backend regardless. (CodeRabbit catch on the first
    // version of the baseline read.)
    const { result } = await pausedHook();
    h.duringDetailedRead = () => result.current.reset();

    await act(async () => {
      await result.current.resolveApproval("APPROVED");
    });

    expect(h.resumeCalls).toHaveLength(0);
    expect(result.current.messages).toHaveLength(0);
    expect(result.current.isPaused).toBe(false);
  });

  it("yields to a history pick still reading when the baseline completes", async () => {
    // selectConversation aborts the resolve controller only AFTER its read
    // succeeds (a failed pick must not cost the conversation on screen). With
    // a SLOW pick, that abort has not happened yet when the baseline read
    // finishes — the abort guard alone passed and the decision landed on the
    // conversation the admin was switching away from. (Copilot catch.)
    const { result } = await pausedHook();
    h.duringDetailedRead = () => {
      // Fires while the baseline read is in flight; sets hydrateAbortController
      // synchronously, then suspends forever on its own read.
      void result.current.selectConversation("conv-slow");
    };

    await act(async () => {
      await result.current.resolveApproval("APPROVED");
    });

    expect(h.resumeCalls).toHaveLength(0);
    expect(result.current.isResolvingPause).toBe(false);
    // The pick never completed — the original conversation is still on screen,
    // its pause intact and decidable again.
    expect(result.current.conversationId).toBe("conv-1");
    expect(result.current.isPaused).toBe(true);
  });

  it("recovers the pause identity with a lightweight retry when the baseline read fails", async () => {
    // The receipt is best-effort but the pause identity is not: a transient
    // baseline failure while decidedPausedAt is null re-opened the
    // poll-to-timeout stall. (Copilot catch.)
    h.frames = [
      {
        type: "done",
        data: JSON.stringify({
          conversationState: "AWAITING_HUMAN",
          // no hitlPausedAt — the old backend's streamed pause
          conversationOutputs: [textOutput("Pending batch one…")],
        }),
      },
    ];
    const rendered = renderHook(() => useOperatorChat(config()));
    await act(async () => {
      await rendered.result.current.send("do a thing");
    });
    expect(rendered.result.current.isPaused).toBe(true);

    // The baseline (detailed) read fails once; the lightweight retry and the
    // poll then see the real snapshots.
    h.duringDetailedRead = () => {
      h.duringDetailedRead = null;
      throw new Error("transient blip");
    };
    h.conversationLogs = [
      // Lightweight identity retry.
      {
        conversationState: "AWAITING_HUMAN",
        hitlPausedAt: "2026-08-16T02:00:00Z",
        conversationOutputs: [textOutput("Pending batch one…")],
      },
      // The resumed turn pauses AGAIN — new identity, must settle promptly.
      {
        conversationState: "AWAITING_HUMAN",
        hitlPausedAt: "2026-08-16T02:02:00Z",
        conversationOutputs: [textOutput("Pending batch two…")],
      },
    ];

    await act(async () => {
      await rendered.result.current.resolveApproval("APPROVED");
    });

    expect(rendered.result.current.resolveError).toBeNull();
    expect(rendered.result.current.isPaused).toBe(true);
    const agents = rendered.result.current.messages.filter((m) => m.role === "agent");
    expect(agents[agents.length - 1]?.content).toBe("Pending batch two…");
  });

  it("recovers the pause identity when the streamed pause carried none", async () => {
    // The SSE done payload historically had no hitlPausedAt (hand-built JSON),
    // so a STREAMED pause left decidedPausedAt null — and the poll's
    // conservative null-fallback then read every re-pause as "the pause we
    // decided", spinning to the full timeout while the next batch sat
    // undecided. Observed live as "the Approve button only works after a
    // weird timeout". The pre-resume baseline read recovers the identity from
    // the REST snapshot — the same serializer the poll compares against.
    h.frames = [
      {
        type: "done",
        data: JSON.stringify({
          conversationState: "AWAITING_HUMAN",
          // no hitlPausedAt — the old backend's done payload
          conversationOutputs: [textOutput("Pending batch one…")],
        }),
      },
    ];
    const rendered = renderHook(() => useOperatorChat(config()));
    await act(async () => {
      await rendered.result.current.send("do a thing");
    });
    expect(rendered.result.current.isPaused).toBe(true);

    h.detailedLogs = [
      // Baseline read: carries the pause identity the stream dropped.
      { hitlPausedAt: "2026-08-16T01:00:00Z", conversationOutputs: [] },
    ];
    h.conversationLogs = [
      // The resumed turn pauses AGAIN — recognisable as NEW only via identity.
      {
        conversationState: "AWAITING_HUMAN",
        hitlPausedAt: "2026-08-16T01:02:00Z",
        conversationOutputs: [textOutput("Pending batch two…")],
      },
    ];

    await act(async () => {
      await rendered.result.current.resolveApproval("APPROVED");
    });

    // Settled on the first poll — no timeout, the new pause became the card.
    expect(rendered.result.current.resolveError).toBeNull();
    expect(rendered.result.current.isPaused).toBe(true);
    const agents = rendered.result.current.messages.filter((m) => m.role === "agent");
    expect(agents[agents.length - 1]?.content).toBe("Pending batch two…");
  });

  it("does not duplicate streamed commentary when the snapshot also carries it as narration", async () => {
    // The backend now persists the model's narration AHEAD of the placeholder,
    // so a streamed pause's done snapshot is [narration, ask] — and the
    // narration is the very text that was just streamed into the bubble.
    // Rendering the snapshot's parts blindly would show it twice.
    const commentary = "Config checks out — I'll now start a test conversation, which needs your approval.";
    const pendingAsk = "I need your approval before I can run startConversation.";
    h.frames = [
      { type: "token", data: commentary },
      {
        type: "done",
        data: JSON.stringify({
          conversationState: "AWAITING_HUMAN",
          hitlPausedAt: "2026-08-16T09:00:00Z",
          conversationOutputs: [{ output: [{ type: "text", text: commentary }, { type: "text", text: pendingAsk }] }],
        }),
      },
    ];
    const { result } = renderHook(() => useOperatorChat(config()));
    await act(async () => {
      await result.current.send("create the agent and test it");
    });

    expect(result.current.messages.map((m) => [m.role, m.content])).toEqual([
      ["user", "create the agent and test it"],
      ["agent", commentary],
      ["agent", pendingAsk],
    ]);
    const askBubble = result.current.messages[result.current.messages.length - 1];
    expect(result.current.pausedPlaceholderId).toBe(askBubble?.id);
  });

  it("back-fills narration from the snapshot when nothing was streamed", async () => {
    // A bare done with no token frames (e.g. the provider answered through the
    // snapshot only) — the persisted narration is the only copy, so it fills
    // the empty bubble and the ask follows as its own bubble; live and reload
    // then agree.
    const narration = "Deploying is a write, so this needs your approval.";
    const pendingAsk = "I need your approval before I can run deployAgent.";
    h.frames = [
      {
        type: "done",
        data: JSON.stringify({
          conversationState: "AWAITING_HUMAN",
          hitlPausedAt: "2026-08-16T09:01:00Z",
          conversationOutputs: [{ output: [{ type: "text", text: narration }, { type: "text", text: pendingAsk }] }],
        }),
      },
    ];
    const { result } = renderHook(() => useOperatorChat(config()));
    await act(async () => {
      await result.current.send("deploy it");
    });

    expect(result.current.messages.filter((m) => m.role === "agent").map((m) => m.content)).toEqual([
      narration,
      pendingAsk,
    ]);
  });

  it("keeps streamed commentary and appends the ask as its own bubble", async () => {
    // The turn streams an explanation of what it is about to do, THEN pauses.
    // Snapping the bubble to the pending text — as this used to — destroyed
    // the one message that explained what the approval was about, the moment
    // the approval card appeared.
    const commentary = "Config checks out — I'll now create the agent, which needs your approval.";
    const pendingAsk = "I need your approval before I can run setupAgent.";
    h.frames = [
      { type: "token", data: commentary },
      {
        type: "done",
        data: JSON.stringify({
          conversationState: "AWAITING_HUMAN",
          hitlPausedAt: "2026-08-16T01:10:00Z",
          conversationOutputs: [textOutput(pendingAsk)],
        }),
      },
    ];
    const { result } = renderHook(() => useOperatorChat(config()));
    await act(async () => {
      await result.current.send("create the agent");
    });

    expect(result.current.isPaused).toBe(true);
    expect(result.current.messages.map((m) => [m.role, m.content])).toEqual([
      ["user", "create the agent"],
      ["agent", commentary],
      ["agent", pendingAsk],
    ]);
    // The APPENDED ask is the anchor the decision reads after — not the
    // commentary bubble.
    const askBubble = result.current.messages[result.current.messages.length - 1];
    expect(result.current.pausedPlaceholderId).toBe(askBubble?.id);
  });

  it("waits past the 90s cap while the turn is observably executing", async () => {
    // A resumed turn chaining model calls and tools legitimately runs for
    // minutes; timing out at 90s while the store said IN_PROGRESS reported a
    // scary failure over a healthy turn. The executing state earns the longer
    // ceiling; the 90s cap still applies to a decision nobody acted on.
    vi.useFakeTimers();
    try {
      const { result } = await pausedHook();
      h.conversationLogs = [
        ...Array.from({ length: 65 }, () => ({
          conversationState: "IN_PROGRESS" as const,
          conversationOutputs: [textOutput("Waiting on a reviewer…")],
        })),
        { conversationState: "READY", conversationOutputs: [textOutput("Done at last.")] },
      ];

      await act(async () => {
        const resolvePromise = result.current.resolveApproval("APPROVED");
        // 65 polls × 1.5s ≈ 97.5s — past the same-pause cap, inside the
        // executing ceiling.
        await vi.advanceTimersByTimeAsync(100_000);
        await resolvePromise;
      });

      expect(result.current.resolveError).toBeNull();
      expect(result.current.isPaused).toBe(false);
      const agents = result.current.messages.filter((m) => m.role === "agent");
      expect(agents[agents.length - 1]?.content).toBe("Done at last.");
    } finally {
      vi.useRealTimers();
    }
  });

  it("does not settle on the resume's persisted IN_PROGRESS window", async () => {
    // Accepting a resume persists AWAITING_HUMAN→IN_PROGRESS immediately (the
    // claim CAS), while the outcome persists only when the turn finishes — so
    // for the whole execution the store answers IN_PROGRESS with the
    // PRE-decision outputs, the pending ask still in them. Reading that as
    // settled re-rendered the old ask as "the answer" (a byte-identical
    // duplicate bubble), cleared isPaused, and left the next pause with no
    // approval controls — observed live as "I approved it and nothing
    // happened", with the approved tools running fine server-side.
    vi.useFakeTimers();
    try {
      const { result } = await pausedHook();
      h.conversationLogs = [
        // The CAS window: state flipped, outputs still pre-decision.
        {
          conversationState: "IN_PROGRESS",
          conversationOutputs: [textOutput("Waiting on a reviewer…")],
        },
        { conversationState: "READY", conversationOutputs: [textOutput("Created the agent.")] },
      ];

      await act(async () => {
        const resolvePromise = result.current.resolveApproval("APPROVED");
        await vi.advanceTimersByTimeAsync(1_500);
        await resolvePromise;
      });

      expect(h.conversationLogs).toHaveLength(0); // polled THROUGH the window
      expect(result.current.isPaused).toBe(false);
      // The stale ask was not duplicated as an answer — one ask, one answer.
      const agents = result.current.messages.filter((m) => m.role === "agent");
      expect(agents.map((m) => m.content)).toEqual([
        "Waiting on a reviewer…",
        "Created the agent.",
      ]);
    } finally {
      vi.useRealTimers();
    }
  });

  it("a two-pause turn shows each explanation exactly once, in order, with the asks coming and going", async () => {
    // The step's output ACCUMULATES on the backend: after pause 2 the settle
    // snapshot is [expl1, expl2, ask2]. expl1 has been on screen since pause 1
    // with the decision + receipt under it; re-rendering it would duplicate it
    // BELOW the decision it preceded. Retrospectively the tab must read exactly
    // like the persisted record: expl1 → (decision) → expl2 → ask2 → (decision)
    // → answer.
    const expl1 = "Creating the agent first — that is a write, so it needs your approval.";
    const ask1 = "I need your approval before I can run setupAgent.";
    const expl2 = "Agent created and deployed. Now starting a test conversation to verify it — approval needed.";
    const ask2 = "I need your approval before I can run startConversation. (approval 2 this turn)";
    const answer = "Done: agent created, deployed and verified.";
    const two = (a: string, b: string) => ({ output: [{ type: "text", text: a }, { type: "text", text: b }] });

    // Pause 1, streamed: the model narrates expl1, then the done carries [expl1, ask1].
    h.frames = [
      { type: "token", data: expl1 },
      { type: "done", data: JSON.stringify({ conversationState: "AWAITING_HUMAN", hitlPausedAt: "2026-08-16T11:00:00Z", conversationOutputs: [two(expl1, ask1)] }) },
    ];
    const { result } = renderHook(() => useOperatorChat(config()));
    await act(async () => { await result.current.send("create an agent and test it"); });
    expect(result.current.messages.filter((m) => m.role === "agent").map((m) => m.content)).toEqual([expl1, ask1]);

    // Approve 1 → re-pause: the accumulated step is [expl1, expl2, ask2].
    h.conversationLogs = [
      { conversationState: "AWAITING_HUMAN", hitlPausedAt: "2026-08-16T11:02:00Z", conversationOutputs: [{ output: [{ type: "text", text: expl1 }, { type: "text", text: expl2 }, { type: "text", text: ask2 }] }] },
    ];
    await act(async () => { await result.current.resolveApproval("APPROVED"); });
    const afterRePause = result.current.messages.map((m) => m.code ?? m.content);
    expect(afterRePause).toEqual(["create an agent and test it", expl1, ask1, "approved", expl2, ask2]);
    expect(result.current.isPaused).toBe(true);
    // The NEW ask is the anchor for the next decision.
    const lastMsg = result.current.messages[result.current.messages.length - 1];
    expect(result.current.pausedPlaceholderId).toBe(lastMsg?.id);

    // Approve 2 → the answer: the settled step is [expl1, expl2, answer].
    h.conversationLogs = [
      { conversationState: "READY", conversationOutputs: [{ output: [{ type: "text", text: expl1 }, { type: "text", text: expl2 }, { type: "text", text: answer }] }] },
    ];
    await act(async () => { await result.current.resolveApproval("APPROVED"); });
    expect(result.current.messages.map((m) => m.code ?? m.content)).toEqual([
      "create an agent and test it", expl1, ask1, "approved", expl2, ask2, "approved", answer,
    ]);
    expect(result.current.isPaused).toBe(false);
  });

  it("adds a receipt of the calls the decision caused to run", async () => {
    // The model often proceeds from an approved call straight into its next
    // tool call with no text between, so "You approved" → next ask showed the
    // created agent nowhere. The receipt is the diff of the step's executed
    // calls (detailed snapshot's httpCalls) across the decision: <name>Request
    // marks execution, <name>_response is only merged on success.
    const { result } = await pausedHook();
    h.detailedLogs = [
      // Baseline: the exempt read the turn ran BEFORE pausing.
      {
        conversationOutputs: [
          { httpCalls: { readAgentDescriptorsRequest: {}, readAgentDescriptors_response: {} } },
        ],
      },
      // Post-settle: baseline calls plus what the approval unlocked — one
      // success, one call that ran but failed (no _response merged).
      {
        conversationOutputs: [
          {
            httpCalls: {
              readAgentDescriptorsRequest: {},
              readAgentDescriptors_response: {},
              setupAgentRequest: {},
              setupAgent_response: {},
              deployAgentRequest: {},
            },
          },
        ],
      },
    ];
    h.conversationLogs = [
      { conversationState: "READY", conversationOutputs: [textOutput("All set.")] },
    ];

    await act(async () => {
      await result.current.resolveApproval("APPROVED");
    });

    const receipt = result.current.messages.find((m) => m.code === "executed");
    expect(receipt?.kind).toBe("notice");
    // Baseline calls are NOT re-listed; the failed call is named honestly.
    expect(receipt?.detail).toBe("setupAgent ✓, deployAgent ✕");
    expect(receipt?.content).toBe("Ran setupAgent ✓, deployAgent ✕");
    // Reads decision → receipt → answer.
    expect(result.current.messages.map((m) => m.code ?? m.content)).toEqual([
      "do a thing",
      "Waiting on a reviewer…",
      "approved",
      "executed",
      "All set.",
    ]);
  });

  it("adds no receipt when the decision caused nothing new to run", async () => {
    // A rejection (or an approval whose calls all failed to start) executes
    // nothing — an empty "Ran" line would be noise, and a receipt listing the
    // pre-pause reads would claim the decision did things it did not do.
    const { result } = await pausedHook();
    const baseline = {
      conversationOutputs: [
        { httpCalls: { readAgentDescriptorsRequest: {}, readAgentDescriptors_response: {} } },
      ],
    };
    h.detailedLogs = [baseline, baseline];
    h.conversationLogs = [
      { conversationState: "READY", conversationOutputs: [textOutput("Understood, stopping.")] },
    ];

    await act(async () => {
      await result.current.resolveApproval("REJECTED");
    });

    expect(result.current.messages.some((m) => m.code === "executed")).toBe(false);
  });

  it("polls until the conversation leaves AWAITING_HUMAN rather than reading once", async () => {
    vi.useFakeTimers();
    try {
      const { result } = await pausedHook();
      // The SAME hitlPausedAt as the pause being decided — i.e. the decision has
      // not been acted on yet. A different one would mean a new card, not a
      // still-outstanding one, and would (correctly) stop the poll.
      h.conversationLogs = [
        { conversationState: "AWAITING_HUMAN", hitlPausedAt: "2026-08-01T10:00:00Z", conversationOutputs: [textOutput("pending #0")] },
        { conversationState: "AWAITING_HUMAN", hitlPausedAt: "2026-08-01T10:00:00Z", conversationOutputs: [textOutput("pending #0")] },
        { conversationState: "READY", conversationOutputs: [textOutput("Finally done.")] },
      ];

      await act(async () => {
        const resolvePromise = result.current.resolveApproval("APPROVED");
        // Two polls come back AWAITING_HUMAN before the loop sleeps past them.
        await vi.advanceTimersByTimeAsync(1_500);
        await vi.advanceTimersByTimeAsync(1_500);
        await resolvePromise;
      });

      expect(h.conversationLogs).toHaveLength(0); // all three were consumed
      expect(result.current.isPaused).toBe(false);
      // The ask stays; the answer lands after it (last agent bubble = the answer).
      const agents = result.current.messages.filter((m) => m.role === "agent");
      expect(agents[agents.length - 1]?.content).toBe("Finally done.");
    } finally {
      vi.useRealTimers();
    }
  });

  it("reports a timeout as resolveError without clearing the pause", async () => {
    vi.useFakeTimers();
    try {
      const { result } = await pausedHook();
      // Every poll still reports the SAME pause — the decision never lands.
      h.conversationLogs = Array.from({ length: 100 }, () => ({
        conversationState: "AWAITING_HUMAN" as const,
        hitlPausedAt: "2026-08-01T10:00:00Z",
        conversationOutputs: [textOutput("pending #0")],
      }));

      await act(async () => {
        const resolvePromise = result.current.resolveApproval("APPROVED");
        await vi.advanceTimersByTimeAsync(95_000);
        await resolvePromise;
      });

      expect(result.current.resolveError).toMatch(/timed out/i);
      // The admin can still decide again — the pause itself is not cleared out
      // from under them by a client-side timeout.
      expect(result.current.isPaused).toBe(true);
    } finally {
      vi.useRealTimers();
    }
  });

  it("cannot distinguish a re-pause when the 409 pause carried no hitlPausedAt", async () => {
    // Pins a deliberate trade-off rather than asserting the ideal. With no
    // timestamp on the pause we decided, pollUntilSettled has nothing to
    // compare against and treats every AWAITING_HUMAN as that same pause — so
    // a genuine re-pause is polled through to the timeout instead of becoming
    // the next approval card. The alternative (treat any pause as new) would
    // clear the banner for a decision still outstanding, which is worse: it
    // loses a pending approval rather than delaying a visible one.
    vi.useFakeTimers();
    try {
      h.sendError = { status: 409, message: "Conflict" };
      // No hitlPausedAt — this is the shape that makes the branch reachable.
      h.conversationLogs = [{ conversationState: "AWAITING_HUMAN" }];
      const { result } = renderHook(() => useOperatorChat(config()));
      await act(async () => {
        await result.current.send("still there?");
      });
      expect(result.current.isPaused).toBe(true);

      // The resumed turn genuinely pauses again, on a different batch.
      h.conversationLogs = Array.from({ length: 100 }, () => ({
        conversationState: "AWAITING_HUMAN" as const,
        hitlPausedAt: "2026-08-01T11:00:00Z",
        conversationOutputs: [textOutput("Batch two pending…")],
      }));

      await act(async () => {
        const resolvePromise = result.current.resolveApproval("APPROVED");
        await vi.advanceTimersByTimeAsync(95_000);
        await resolvePromise;
      });

      expect(result.current.resolveError).toMatch(/timed out/i);
      expect(result.current.isPaused).toBe(true);
      // The second batch's pending message never became a card.
      // Was pinned to the FIXTURE-served reason — a field the real wire
      // never carries. Null is the honest value on every snapshot path.
      expect(result.current.pauseReason).toBeNull();
    } finally {
      vi.useRealTimers();
    }
  });

  it("sends the pauseId the reviewer was shown, in preference to the displayed start", async () => {
    const { result } = await pausedHook();
    h.conversationLogs = [{ conversationState: "READY", conversationOutputs: [textOutput("ok")] }];

    await act(async () => {
      await result.current.resolveApproval("REJECTED", undefined, undefined, { pauseId: "1785581400000" });
    });

    expect(h.resumeCalls).toHaveLength(1);
    expect(h.resumeCalls[0]!.decision).toMatchObject({ verdict: "REJECTED", pauseId: "1785581400000" });
  });

  it("refuses a decision when the conversation is now paused on a different pause", async () => {
    // The card showed the 10:00 pause; by the time the reviewer clicks, another
    // window resolved it and the turn paused again at 11:00. A bare REJECTED
    // would have been applied to the 11:00 batch nobody reviewed.
    const { result } = await pausedHook();
    h.detailedLogs = [{ hitlPausedAt: "2026-08-01T11:00:00Z" } as never];

    await act(async () => {
      await result.current.resolveApproval("REJECTED");
    });

    expect(h.resumeCalls).toEqual([]);
    expect(result.current.resolveError).toMatch(/changed/i);
    expect(result.current.isPaused).toBe(true);
  });

  it("reports resumeConversation failing as resolveError, without polling", async () => {
    const { result } = await pausedHook();
    const { resumeConversation } = await import("@eddi/app-kit/lib/api/hitl");
    vi.mocked(resumeConversation).mockRejectedValueOnce({ status: 500, message: "backend exploded" });

    await act(async () => {
      await result.current.resolveApproval("REJECTED");
    });

    expect(result.current.resolveError).toContain("backend exploded");
    expect(result.current.isPaused).toBe(true);
  });

  it("does nothing when there is no conversation to resolve", async () => {
    const { result } = renderHook(() => useOperatorChat(config()));
    await act(async () => {
      await result.current.resolveApproval("APPROVED");
    });
    expect(h.resumeCalls).toEqual([]);
  });
});

describe("a turn orphaned by a mid-stream reset", () => {
  it("does not graft its trace onto the fresh conversation once it finally settles", async () => {
    // Two task events straddle a reset fired between them: the first is
    // recorded, wiped out by the reset, then the second re-accumulates into
    // `events` under the SAME (now stale, discarded) turn. The turn's own
    // `finally` must recognize the store has since moved on — via the shared
    // store's abortController, not a per-mount ref — and not write that
    // reaccumulated trace into the freshly-reset, unrelated state.
    h.frames = [
      { type: "task_start", data: JSON.stringify({ taskId: "t0", taskType: "httpcall" }) },
      { type: "task_start", data: JSON.stringify({ taskId: "t1", taskType: "httpcall" }) },
      { type: "done", data: JSON.stringify({ conversationState: "READY" }) },
    ];
    const { result } = renderHook(() => useOperatorChat(config()));
    let resetOnce = false;
    h.duringStream = () => {
      if (!resetOnce) {
        resetOnce = true;
        result.current.reset();
      }
    };

    await act(async () => {
      await result.current.send("hi");
    });

    expect(result.current.conversationId).toBeNull();
    expect(result.current.messages).toEqual([]);
    expect(result.current.tracesByMessageId).toEqual({});
  });
});

afterEach(() => {
  vi.restoreAllMocks();
  // Since Vitest 4, restoreAllMocks only restores vi.spyOn spies. It no longer
  // resets the vi.fn()s in the vi.mock factories above, so their call history
  // and any queued mockImplementationOnce would leak into the next test (a
  // "called once" assertion counted 43). resetAllMocks returns each one to its
  // factory implementation, which is what restoreAllMocks used to do.
  vi.resetAllMocks();
});

describe("stop keeps the trace of what the turn already did", () => {
  it("files the partial trace under the stopped answer", async () => {
    // stop() nulled the controller, and the send's finally only files a trace
    // for the CURRENT turn — so stopping threw away the reads behind the
    // partial answer on screen.
    h.frames = [
      { type: "task_start", data: JSON.stringify({ taskId: "llm", taskType: "langchain", index: 0 }) },
      {
        type: "task_complete",
        data: JSON.stringify({ taskId: "llm", taskType: "langchain", index: 0, durationMs: 5 }),
      },
      { type: "token", data: "Partial" },
    ];
    const { result } = renderHook(() => useOperatorChat(config()));
    let stopped = false;
    h.duringStream = () => {
      const state = useOperatorChatStore.getState();
      if (!stopped && state.messages.some((m) => m.content === "Partial")) {
        stopped = true;
        state.stop();
      }
    };

    await act(async () => {
      await result.current.send("which agents exist?");
    });

    expect(stopped).toBe(true);
    const answer = result.current.messages.find((m) => m.role === "agent");
    expect(answer?.content).toBe("Partial");
    expect(answer?.isStreaming).toBe(false);
    const trace = result.current.tracesByMessageId[answer!.id];
    expect(trace?.map((e) => e.taskId)).toEqual(["llm", "llm"]);
    expect(result.current.events).toEqual([]);
    expect(result.current.isStreaming).toBe(false);
  });

  it("ignores frames the stream had already buffered when Stop was pressed", async () => {
    // The generator does not check the abort signal before each yield, so a
    // token already buffered kept writing into the answer stop() had settled.
    h.frames = [
      { type: "token", data: "Partial" },
      { type: "token", data: " and more after stop" },
    ];
    const { result } = renderHook(() => useOperatorChat(config()));
    let stopped = false;
    h.duringStream = () => {
      const state = useOperatorChatStore.getState();
      if (!stopped && state.messages.some((m) => m.content === "Partial")) {
        stopped = true;
        state.stop();
      }
    };

    await act(async () => {
      await result.current.send("which agents exist?");
    });

    expect(stopped).toBe(true);
    const answer = result.current.messages.find((m) => m.role === "agent");
    expect(answer?.content).toBe("Partial");
  });
});

/**
 * A turn can fail with NO stream-level error: the backend emits task_failed for
 * the failing step, streams zero tokens, and closes normally. That combination
 * used to leave an empty agent bubble and nothing else — the admin had to read
 * the server log to learn the turn failed at all (seen live when a provider
 * rejected the stored LLM config's temperature).
 */
describe("a failed turn that streams nothing", () => {
  it("surfaces the failing step and its summary as the chat error", async () => {
    h.frames = [
      {
        type: "task_failed",
        data: JSON.stringify({
          taskId: "t9",
          taskType: "ai.labs.langchain",
          index: 9,
          errorType: "unknown",
          errorSummary: "`temperature` is deprecated for this model.",
        }),
      },
      { type: "done", data: JSON.stringify({ conversationState: "READY" }) },
    ];

    const { result } = renderHook(() => useOperatorChat(config()));
    await act(async () => {
      await result.current.send("hi");
    });

    expect(result.current.error).toMatch(/langchain step failed/);
    expect(result.current.error).toMatch(/temperature/);
  });

  it("points at the server log when the failure carries no summary", async () => {
    h.frames = [
      {
        type: "task_failed",
        data: JSON.stringify({ taskId: "t9", taskType: "ai.labs.langchain", index: 9 }),
      },
      { type: "done", data: JSON.stringify({ conversationState: "READY" }) },
    ];

    const { result } = renderHook(() => useOperatorChat(config()));
    await act(async () => {
      await result.current.send("hi");
    });

    expect(result.current.error).toMatch(/server log has the full error/i);
  });

  it("stays quiet when a step failed but the turn still answered", async () => {
    // A recovered turn (retry, fallback content) must not append a scary error
    // to a visible answer.
    h.frames = [
      {
        type: "task_failed",
        data: JSON.stringify({ taskId: "t2", taskType: "ai.labs.httpcalls", index: 2 }),
      },
      { type: "token", data: "Here is your answer." },
      { type: "done", data: JSON.stringify({ conversationState: "READY" }) },
    ];

    const { result } = renderHook(() => useOperatorChat(config()));
    await act(async () => {
      await result.current.send("hi");
    });

    expect(result.current.error).toBeNull();
  });

  it("does not double-report when the turn paused instead of failing", async () => {
    h.frames = [
      {
        type: "task_failed",
        data: JSON.stringify({ taskId: "t2", taskType: "ai.labs.httpcalls", index: 2 }),
      },
      {
        type: "done",
        data: JSON.stringify({
          conversationState: "AWAITING_HUMAN",
          conversationOutputs: [textOutput("Waiting…")],
        }),
      },
    ];

    const { result } = renderHook(() => useOperatorChat(config()));
    await act(async () => {
      await result.current.send("do a write");
    });

    expect(result.current.isPaused).toBe(true);
    expect(result.current.error).toBeNull();
  });
});

/**
 * CodeRabbit (PR #143): a turn can answer entirely through the done snapshot —
 * zero token frames — and an earlier recoverable task_failed must not overwrite
 * that answer with an error banner.
 */
describe("a turn that answers via the done snapshot despite an earlier task_failed", () => {
  it("backfills the answer and raises no error", async () => {
    h.frames = [
      {
        type: "task_failed",
        data: JSON.stringify({ taskId: "t2", taskType: "ai.labs.httpcalls", index: 2 }),
      },
      {
        type: "done",
        data: JSON.stringify({
          conversationState: "READY",
          conversationOutputs: [textOutput("Recovered — here is the answer.")],
        }),
      },
    ];

    const { result } = renderHook(() => useOperatorChat(config()));
    await act(async () => {
      await result.current.send("hi");
    });

    expect(result.current.error).toBeNull();
    const agentMessage = result.current.messages.find((m) => m.role === "agent");
    expect(agentMessage?.content).toBe("Recovered — here is the answer.");
  });

  it("still reports the failure when the snapshot carries no output either", async () => {
    h.frames = [
      {
        type: "task_failed",
        data: JSON.stringify({ taskId: "t2", taskType: "ai.labs.langchain", index: 2 }),
      },
      { type: "done", data: JSON.stringify({ conversationState: "READY", conversationOutputs: [] }) },
    ];

    const { result } = renderHook(() => useOperatorChat(config()));
    await act(async () => {
      await result.current.send("hi");
    });

    expect(result.current.error).toMatch(/langchain step failed/);
  });
});

describe("attachments on a turn", () => {
  it("merges attachment_* refs into the turn context and shows chips on the user bubble", async () => {
    h.frames = [{ type: "done", data: JSON.stringify({ conversationState: "READY" }) }];

    const { result } = renderHook(() => useOperatorChat(config()));
    await act(async () => {
      await result.current.send("look at this", undefined, [
        {
          storageRef: "ref-9",
          fileName: "shot.png",
          mimeType: "image/png",
          sizeBytes: 4,
          forwardableInline: true,
          previewUrl: "blob:preview",
        },
      ]);
    });

    // The backend contract: attachment_N context entries carrying the ref.
    expect(h.sentInputs[0]?.context?.attachment_0).toEqual({
      type: "object",
      value: { storageRef: "ref-9", fileName: "shot.png" },
    });
    // The sent bubble carries the display chips.
    const userMessage = result.current.messages.find((m) => m.role === "user");
    expect(userMessage?.attachments?.[0]?.fileName).toBe("shot.png");
    expect(userMessage?.attachments?.[0]?.previewUrl).toBe("blob:preview");
  });

  it("keeps how far a large document is read on the sent bubble", async () => {
    h.frames = [{ type: "done", data: JSON.stringify({ conversationState: "READY" }) }];
    const reading = { conversationId: "conv-1", storageRef: "ref-big", state: "queued" };

    const { result } = renderHook(() => useOperatorChat(config()));
    await act(async () => {
      await result.current.send("read it", undefined, [
        { storageRef: "ref-big", fileName: "big.pdf", mimeType: "application/pdf", forwardableInline: false, reading },
      ]);
    });

    const userMessage = result.current.messages.find((m) => m.role === "user");
    expect(userMessage?.attachments?.[0]).toMatchObject({ storageRef: "ref-big", reading });
  });

  it("allows an attachment-only turn (no text)", async () => {
    h.frames = [{ type: "done", data: JSON.stringify({ conversationState: "READY" }) }];

    const { result } = renderHook(() => useOperatorChat(config()));
    await act(async () => {
      await result.current.send("", undefined, [
        { storageRef: "ref-1", fileName: "doc.pdf", mimeType: "application/pdf", sizeBytes: 10 },
      ]);
    });

    expect(h.sentInputs).toHaveLength(1);
    expect(h.sentInputs[0]?.context?.attachment_0).toBeDefined();
  });

  it("still refuses a turn with neither text nor attachments", async () => {
    const { result } = renderHook(() => useOperatorChat(config()));
    await act(async () => {
      await result.current.send("", undefined, []);
    });
    expect(h.sentInputs).toHaveLength(0);
  });

  it("ensureConversation creates the conversation once and then reuses it", async () => {
    const { result } = renderHook(() => useOperatorChat(config()));

    let first = "";
    let second = "";
    await act(async () => {
      first = await result.current.ensureConversation();
      second = await result.current.ensureConversation();
    });

    expect(first).toBe("conv-1");
    expect(second).toBe("conv-1");
    // send() must then REUSE the lazily-created conversation, not start another.
    h.frames = [{ type: "done", data: JSON.stringify({ conversationState: "READY" }) }];
    await act(async () => {
      await result.current.send("hi");
    });
    const { startConversation } = await import("@eddi/app-kit/lib/api/chat");
    expect(vi.mocked(startConversation)).toHaveBeenCalledTimes(1);
  });
});

describe("streamed interim text vs the canonical answer", () => {
  it("snaps the bubble to the done snapshot's text when rounds streamed interim commentary", async () => {
    // Tool-enabled turns stream every model round: "Let me check…" (interim,
    // discarded from memory) then the final answer. The resting bubble must
    // equal what a reload would show — the snapshot text alone.
    h.frames = [
      { type: "token", data: "Let me check the agents… " },
      { type: "token", data: "There are 3 agents deployed." },
      {
        type: "done",
        data: JSON.stringify({
          conversationState: "READY",
          conversationOutputs: [textOutput("There are 3 agents deployed.")],
        }),
      },
    ];

    const { result } = renderHook(() => useOperatorChat(config()));
    await act(async () => {
      await result.current.send("how many agents?");
    });

    const agentMessage = result.current.messages.find((m) => m.role === "agent");
    expect(agentMessage?.content).toBe("There are 3 agents deployed.");
  });

  it("leaves the bubble alone when the streamed text already equals the snapshot", async () => {
    h.frames = [
      { type: "token", data: "Same answer" },
      {
        type: "done",
        data: JSON.stringify({
          conversationState: "READY",
          conversationOutputs: [textOutput("Same answer")],
        }),
      },
    ];

    const { result } = renderHook(() => useOperatorChat(config()));
    await act(async () => {
      await result.current.send("hi");
    });

    const agentMessage = result.current.messages.find((m) => m.role === "agent");
    expect(agentMessage?.content).toBe("Same answer");
  });

  it("a paused turn keeps its interim commentary, with the ask as its own bubble", async () => {
    // Used to pin the opposite: the bubble was SNAPPED to the pending text,
    // which destroyed the one message explaining what the approval was about
    // the moment the approval card appeared — reported live as a bug. The
    // commentary is this tab's record (a reload shows only the stored ask),
    // same as the decision entries.
    h.frames = [
      { type: "token", data: "I will rename the agent now… " },
      {
        type: "done",
        data: JSON.stringify({
          conversationState: "AWAITING_HUMAN",
          conversationOutputs: [textOutput("Waiting for your approval to rename the agent.")],
        }),
      },
    ];

    const { result } = renderHook(() => useOperatorChat(config()));
    await act(async () => {
      await result.current.send("rename it");
    });

    const agents = result.current.messages.filter((m) => m.role === "agent");
    expect(agents.map((m) => m.content)).toEqual([
      "I will rename the agent now… ",
      "Waiting for your approval to rename the agent.",
    ]);
    expect(result.current.isPaused).toBe(true);
    expect(result.current.pausedPlaceholderId).toBe(agents[1]?.id);
  });
});

describe("attachment preview lifecycle in the store", () => {
  it("reset() revokes sent-bubble preview URLs before dropping the messages", async () => {
    const revoked: string[] = [];
    const original = URL.revokeObjectURL;
    URL.revokeObjectURL = (url: string) => revoked.push(url);
    try {
      h.frames = [{ type: "done", data: JSON.stringify({ conversationState: "READY" }) }];
      const { result } = renderHook(() => useOperatorChat(config()));
      await act(async () => {
        await result.current.send("here", undefined, [
          { storageRef: "r1", fileName: "img.png", mimeType: "image/png", sizeBytes: 3, previewUrl: "blob:img-1" },
        ]);
      });

      await act(async () => {
        result.current.reset();
      });

      expect(revoked).toContain("blob:img-1");
    } finally {
      URL.revokeObjectURL = original;
    }
  });

  it("a 409-refused send revokes the dropped optimistic bubble's previews", async () => {
    const revoked: string[] = [];
    const original = URL.revokeObjectURL;
    URL.revokeObjectURL = (url: string) => revoked.push(url);
    try {
      h.sendError = { status: 409, message: "Conflict" };
      // The 409 path reads the pause reason afterwards.
      h.conversationLogs = [{ conversationState: "AWAITING_HUMAN" }];
      const { result } = renderHook(() => useOperatorChat(config()));
      await act(async () => {
        await result.current.send("try", undefined, [
          { storageRef: "r2", fileName: "shot.png", mimeType: "image/png", sizeBytes: 3, previewUrl: "blob:img-2" },
        ]);
      });

      expect(revoked).toContain("blob:img-2");
    } finally {
      URL.revokeObjectURL = original;
    }
  });

  it("a send refused while another surface streams revokes the drained previews", async () => {
    const revoked: string[] = [];
    const original = URL.revokeObjectURL;
    URL.revokeObjectURL = (url: string) => revoked.push(url);
    try {
      useOperatorChatStore.setState({ isStreaming: true });
      const { result } = renderHook(() => useOperatorChat(config()));
      await act(async () => {
        await result.current.send("busy", undefined, [
          { storageRef: "r3", fileName: "doc.pdf", mimeType: "application/pdf", sizeBytes: 3, previewUrl: "blob:img-3" },
        ]);
      });

      expect(h.sentInputs).toHaveLength(0);
      expect(revoked).toContain("blob:img-3");
    } finally {
      URL.revokeObjectURL = original;
      useOperatorChatStore.setState({ isStreaming: false });
    }
  });
});

describe("ensureConversation concurrency", () => {
  it("two concurrent calls share one create — the second must not orphan the first gesture's upload", async () => {
    const { startConversation } = await import("@eddi/app-kit/lib/api/chat");
    vi.mocked(startConversation).mockClear();

    const { result } = renderHook(() => useOperatorChat(config()));
    let first = "";
    let second = "";
    await act(async () => {
      const [a, b] = await Promise.all([
        result.current.ensureConversation(),
        result.current.ensureConversation(),
      ]);
      first = a;
      second = b;
    });

    expect(first).toBe("conv-1");
    expect(second).toBe("conv-1");
    expect(vi.mocked(startConversation)).toHaveBeenCalledTimes(1);
  });

  it("a reset() during the in-flight create does not resurrect the conversation", async () => {
    const { startConversation } = await import("@eddi/app-kit/lib/api/chat");
    vi.mocked(startConversation).mockClear();
    let release: (id: string) => void = () => {};
    vi.mocked(startConversation).mockImplementationOnce(
      () => new Promise<string>((resolve) => { release = resolve; }),
    );

    const { result } = renderHook(() => useOperatorChat(config()));
    let created: Promise<string>;
    act(() => {
      created = result.current.ensureConversation();
    });
    await act(async () => {
      result.current.reset();
      release("conv-late");
      await created!;
    });

    expect(useOperatorChatStore.getState().conversationId).toBeNull();
  });
});

/**
 * A decision must ALWAYS produce a visible continuation.
 *
 * Observed: the approver clicked Approve, the resumed turn came back with no
 * output because it had paused again on the same tool, and NOTHING was added to
 * the transcript — approving looked identical to nothing happening. The decision
 * itself, and the reason there is no answer, are now recorded either way.
 */
describe("resolveApproval — every decision leaves a trace", () => {
  async function pausedHook() {
    h.frames = [
      {
        type: "done",
        data: JSON.stringify({
          conversationState: "AWAITING_HUMAN",
          hitlPausedAt: "2026-08-01T10:00:00Z",
          conversationOutputs: [textOutput("Waiting on a reviewer…")],
        }),
      },
    ];
    const rendered = renderHook(() => useOperatorChat(config()));
    await act(async () => {
      await rendered.result.current.send("do a thing");
    });
    expect(rendered.result.current.isPaused).toBe(true);
    return rendered;
  }

  it("records the approval even when the resumed turn returns no text", async () => {
    const { result } = await pausedHook();
    h.conversationLogs = [{ conversationState: "READY", conversationOutputs: [] }];

    await act(async () => {
      await result.current.resolveApproval("APPROVED");
    });

    const system = result.current.messages.filter((m) => m.role === "system");
    expect(system.map((m) => m.code)).toEqual(["approved", "noReply"]);
  });

  it("says the turn paused again rather than going silent", async () => {
    const { result } = await pausedHook();
    h.conversationLogs = [
      {
        conversationState: "AWAITING_HUMAN",
        hitlPausedAt: "2026-08-01T10:05:00Z",
        conversationOutputs: [],
      },
    ];

    await act(async () => {
      await result.current.resolveApproval("APPROVED");
    });

    const codes = result.current.messages.filter((m) => m.role === "system").map((m) => m.code);
    expect(codes).toEqual(["approved", "rePaused"]);
    expect(result.current.isPaused).toBe(true);
  });

  it("records a rejection too", async () => {
    const { result } = await pausedHook();
    h.conversationLogs = [{ conversationState: "READY", conversationOutputs: [textOutput("Stopped.")] }];

    await act(async () => {
      await result.current.resolveApproval("REJECTED");
    });

    const system = result.current.messages.filter((m) => m.role === "system");
    expect(system).toHaveLength(1);
    expect(system[0]!.code).toBe("rejected");
  });

  // The banner submits "approve these, not that one" as a top-level APPROVED
  // carrying per-call REJECTEDs. Recording that as a flat "approved" would put a
  // claim in the permanent transcript the approver never made.
  it("calls a partly-rejected batch partial, not approved", async () => {
    const { result } = await pausedHook();
    h.conversationLogs = [{ conversationState: "READY", conversationOutputs: [textOutput("Did the rest.")] }];

    await act(async () => {
      await result.current.resolveApproval("APPROVED", undefined, {
        "call-1": { verdict: "APPROVED" },
        "call-2": { verdict: "REJECTED" },
        "call-3": { verdict: "REJECTED" },
      });
    });

    const system = result.current.messages.filter((m) => m.role === "system");
    expect(system).toHaveLength(1);
    expect(system[0]!.code).toBe("partial");
    expect(system[0]!.count).toBe(2);
  });

  it("stays 'approved' when the per-call map only amends, rejecting nothing", async () => {
    const { result } = await pausedHook();
    h.conversationLogs = [{ conversationState: "READY", conversationOutputs: [textOutput("Done.")] }];

    await act(async () => {
      await result.current.resolveApproval("APPROVED", undefined, {
        "call-1": { verdict: "APPROVED", amendedArguments: '{"n":1}' },
      });
    });

    const system = result.current.messages.filter((m) => m.role === "system");
    expect(system[0]!.code).toBe("approved");
    // No count on a non-partial entry: it is the plural argument for exactly one key.
    expect(system[0]!.count).toBeUndefined();
  });

  it("adds no outcome notice when there IS an answer — the answer is the continuation", async () => {
    const { result } = await pausedHook();
    h.conversationLogs = [{ conversationState: "READY", conversationOutputs: [textOutput("Created it.")] }];

    await act(async () => {
      await result.current.resolveApproval("APPROVED");
    });

    const codes = result.current.messages.filter((m) => m.role === "system").map((m) => m.code);
    expect(codes).toEqual(["approved"]);
    expect(result.current.messages.some((m) => m.content === "Created it.")).toBe(true);
  });
});

describe("a stream that ends without done or error", () => {
  const LOST = "Connection lost — the response may be incomplete.";

  it("shows an error and drops the blank bubble", async () => {
    h.frames = [];

    const { result } = renderHook(() => useOperatorChat(config()));
    await act(async () => {
      await result.current.send("hi");
    });

    expect(result.current.error).toBe(LOST);
    expect(result.current.isStreaming).toBe(false);
    expect(result.current.messages.map((m) => m.role)).toEqual(["user"]);
  });

  it("keeps a partial reply and says it may be incomplete", async () => {
    h.frames = [{ type: "token", data: "Half of an ans" }];

    const { result } = renderHook(() => useOperatorChat(config()));
    await act(async () => {
      await result.current.send("hi");
    });

    expect(result.current.error).toBe(LOST);
    expect(result.current.messages.find((m) => m.role === "agent")?.content).toBe("Half of an ans");
  });

  it("keeps the reason of an error event", async () => {
    h.frames = [{ type: "error", data: JSON.stringify({ message: "Quota exceeded" }) }];

    const { result } = renderHook(() => useOperatorChat(config()));
    await act(async () => {
      await result.current.send("hi");
    });

    expect(result.current.error).toBe("Quota exceeded");
  });

  it("is not reported for a turn the user stopped", async () => {
    h.frames = [{ type: "token", data: "Half" }];
    h.duringStream = () => useOperatorChatStore.getState().stop();

    const { result } = renderHook(() => useOperatorChat(config()));
    await act(async () => {
      await result.current.send("hi");
    });

    expect(result.current.error).toBeNull();
  });
});
