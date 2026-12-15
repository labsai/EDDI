import { describe, expect, it, vi } from "vitest";
import type { GroupSSEEvent } from "@eddi/core/groups";
import { GroupDiscussion, initialGroupStreamState, type GroupTransport } from "./group-discussion";

/*
 * The team kind's controller on its own: no React, no store library, a fake
 * transport. The apps' half (the Zustand binding, the hook, the board and the
 * workspace) is covered by their suites — ui/manager/src/hooks/__tests__/
 * use-group-discussion-stream*.test.ts and the Workforce board tests.
 */

/** A stream the test feeds frame by frame, then ends or breaks. */
function feed() {
  const queue: Array<GroupSSEEvent | Error | null> = [];
  let wake: (() => void) | null = null;
  const push = (item: GroupSSEEvent | Error | null) => {
    queue.push(item);
    wake?.();
  };
  async function* iterate(): AsyncGenerator<GroupSSEEvent> {
    for (;;) {
      if (queue.length === 0) await new Promise<void>((resolve) => (wake = resolve));
      wake = null;
      const next = queue.shift();
      if (next === null || next === undefined) return;
      if (next instanceof Error) throw next;
      yield next;
    }
  }
  return {
    events: iterate(),
    send: (type: string, data: unknown) => push({ type: type as GroupSSEEvent["type"], data: JSON.stringify(data) }),
    end: () => push(null),
    fail: (e: Error) => push(e),
  };
}

const tick = () => new Promise((resolve) => setTimeout(resolve, 0));

function transport(overrides: Partial<GroupTransport<string>> = {}): GroupTransport<string> {
  return {
    discuss: vi.fn(),
    continueRound: vi.fn(),
    approve: vi.fn(),
    cancel: vi.fn().mockResolvedValue(undefined),
    isAlreadyEnded: (e) => e instanceof Error && e.message === "409",
    ...overrides,
  };
}

describe("GroupDiscussion", () => {
  it("builds the transcript of a run from its events and settles on group_complete", async () => {
    const stream = feed();
    const discussion = new GroupDiscussion({ groupId: "g1", transport: transport({ discuss: () => stream.events }) });
    const seen: boolean[] = [];
    discussion.subscribe(() => seen.push(discussion.getSnapshot().isStreaming));

    const run = discussion.start("Should we ship?");
    expect(discussion.getSnapshot()).toMatchObject({ isStreaming: true, state: "IN_PROGRESS", connected: false });

    stream.send("group_start", { groupConversationId: "gc-1", question: "Should we ship?" });
    stream.send("phase_start", { phaseIndex: 0, phaseName: "Opinions", phaseType: "OPINION" });
    stream.send("speaker_start", { agentId: "a1", displayName: "Analyst", phaseIndex: 0 });
    stream.send("speaker_complete", { agentId: "a1", displayName: "Analyst", response: "Yes.", phaseIndex: 0 });
    stream.send("group_complete", { synthesizedAnswer: "Ship it.", state: "COMPLETED" });
    await run;

    const state = discussion.getSnapshot();
    expect(state.conversationId).toBe("gc-1");
    expect(state.state).toBe("COMPLETED");
    expect(state.isStreaming).toBe(false);
    expect(state.connected).toBe(true);
    expect(state.synthesizedAnswer).toBe("Ship it.");
    expect(state.transcript.map((e) => [e.type, e.content])).toEqual([
      ["QUESTION", "Should we ship?"],
      ["OPINION", "Yes."],
    ]);
    expect(state.activeSpeakers.size).toBe(0);
    expect(seen[seen.length - 1]).toBe(false);
  });

  it("drops the late writes of a run a newer one replaced", async () => {
    const first = feed();
    const second = feed();
    const discuss = vi.fn().mockReturnValueOnce(first.events).mockReturnValueOnce(second.events);
    const discussion = new GroupDiscussion({ groupId: "g1", transport: transport({ discuss }) });

    const firstRun = discussion.start("one");
    first.send("group_start", { groupConversationId: "gc-1", question: "one" });
    await tick();
    const secondRun = discussion.start("two");
    // The replaced stream still delivers a frame and then fails: neither may land.
    first.send("group_complete", { synthesizedAnswer: "stale", state: "COMPLETED" });
    first.fail(new Error("socket closed"));
    await firstRun;

    expect(discussion.getSnapshot()).toMatchObject({ isStreaming: true, conversationId: null, synthesizedAnswer: null });
    second.send("group_start", { groupConversationId: "gc-2", question: "two" });
    second.send("group_complete", { synthesizedAnswer: "fresh", state: "COMPLETED" });
    await secondRun;
    expect(discussion.getSnapshot()).toMatchObject({ conversationId: "gc-2", synthesizedAnswer: "fresh", state: "COMPLETED" });
  });

  it("marks a refusal before the first frame FAILED, and a drop after it interrupted", async () => {
    const refused = new GroupDiscussion({
      groupId: "g1",
      transport: transport({
        discuss: () => ({
          [Symbol.asyncIterator]: () => ({
            next: () => Promise.reject(new Error("question is required (HTTP 400)")),
          }),
        }),
      }),
    });
    await refused.start("");
    expect(refused.getSnapshot()).toMatchObject({ state: "FAILED", error: "question is required (HTTP 400)", isStreaming: false });

    const stream = feed();
    const dropped = new GroupDiscussion({ groupId: "g2", transport: transport({ discuss: () => stream.events }) });
    const run = dropped.start("q");
    stream.send("group_start", { groupConversationId: "gc-1", question: "q" });
    stream.fail(new Error("proxy timeout"));
    await run;
    // The run may still be going on the server: not a failure.
    expect(dropped.getSnapshot()).toMatchObject({ state: "IN_PROGRESS", interrupted: true, isStreaming: false, error: null });
  });

  it("sends a Stop pressed before the conversation had an id as soon as group_start names it", async () => {
    const stream = feed();
    const cancel = vi.fn().mockResolvedValue(undefined);
    const discussion = new GroupDiscussion({ groupId: "g1", transport: transport({ discuss: () => stream.events, cancel }) });

    const run = discussion.start("q");
    await expect(discussion.cancel()).resolves.toBe("pending");
    expect(discussion.getSnapshot().cancelRequested).toBe(true);
    expect(cancel).not.toHaveBeenCalled();

    stream.send("group_start", { groupConversationId: "gc-1", question: "q" });
    await run;
    expect(cancel).toHaveBeenCalledWith("g1", "gc-1");
    expect(discussion.getSnapshot()).toMatchObject({ state: "CANCELLED", isStreaming: false, cancelRequested: false });
  });

  it("leaves the outcome to the stored document when the discussion had already ended (409)", async () => {
    const stream = feed();
    const cancel = vi.fn().mockRejectedValue(new Error("409"));
    const discussion = new GroupDiscussion({ groupId: "g1", transport: transport({ discuss: () => stream.events, cancel }) });
    const run = discussion.start("q");
    stream.send("group_start", { groupConversationId: "gc-1", question: "q" });
    await tick();

    await expect(discussion.cancel()).resolves.toBe("alreadyEnded");
    expect(discussion.getSnapshot()).toMatchObject({ state: "IN_PROGRESS", isStreaming: false });
    stream.end();
    await run;
  });

  it("keeps following the run when the Stop itself is refused, and rethrows", async () => {
    const stream = feed();
    const cancel = vi.fn().mockRejectedValue(new Error("403"));
    const discussion = new GroupDiscussion({ groupId: "g1", transport: transport({ discuss: () => stream.events, cancel }) });
    const run = discussion.start("q");
    stream.send("group_start", { groupConversationId: "gc-1", question: "q" });
    await tick();

    await expect(discussion.cancel()).rejects.toThrow("403");
    expect(discussion.getSnapshot()).toMatchObject({ isStreaming: true, cancelRequested: false });
    stream.end();
    await run;
  });

  it("resolves whenAccepted on the first frame, and false when the request is refused", async () => {
    const stream = feed();
    const discussion = new GroupDiscussion({ groupId: "g1", transport: transport({ discuss: () => stream.events }) });
    await expect(discussion.whenAccepted()).resolves.toBe(false);

    const run = discussion.start("q");
    const accepted = discussion.whenAccepted();
    stream.send("group_start", { groupConversationId: "gc-1", question: "q" });
    await expect(accepted).resolves.toBe(true);
    stream.end();
    await run;
  });

  it("does not count a refusal sent as the first frame as accepted", async () => {
    // As RestGroupConversation answers a start it refuses after opening the
    // stream (an exhausted team budget, a group with no members): 200, then one
    // `group_error`.
    const stream = feed();
    const discussion = new GroupDiscussion({ groupId: "g1", transport: transport({ discuss: () => stream.events }) });
    const run = discussion.start("q");
    const accepted = discussion.whenAccepted();
    stream.send("group_error", { error: "Team budget exhausted" });
    await expect(accepted).resolves.toBe(false);
    expect(discussion.getSnapshot()).toMatchObject({ state: "FAILED", connected: false, error: "Team budget exhausted" });
    stream.end();
    await run;
  });

  it("does not count a refused continuation as accepted either", async () => {
    const stream = feed();
    const discussion = new GroupDiscussion({
      groupId: "g1",
      transport: transport({ continueRound: () => stream.events }),
    });
    const run = discussion.continueRound("gc-1", "follow-up", { id: "gc-1", transcript: [] } as never);
    const accepted = discussion.whenAccepted();
    stream.send("group_error", { error: "Attachment quota exceeded" });
    await expect(accepted).resolves.toBe(false);
    stream.end();
    await run;
  });

  it("counts a continuation that failed after the server took it as accepted", async () => {
    const stream = feed();
    const discussion = new GroupDiscussion({
      groupId: "g1",
      transport: transport({ continueRound: () => stream.events }),
    });
    const run = discussion.continueRound("gc-1", "follow-up", { id: "gc-1", transcript: [] } as never);
    const accepted = discussion.whenAccepted();
    stream.send("group_error", { error: "The continuation could not be completed.", admitted: true });
    await expect(accepted).resolves.toBe(true);
    stream.end();
    await run;
  });

  it("appends a continued round to the stored transcript instead of replacing it", async () => {
    const stream = feed();
    const continueRound = vi.fn().mockReturnValue(stream.events);
    const discussion = new GroupDiscussion({ groupId: "g1", transport: transport({ continueRound }) });
    const seed = {
      id: "gc-1",
      transcript: [
        { speakerAgentId: "user", speakerDisplayName: "User", content: "first", type: "QUESTION", phaseIndex: -1, phaseName: null, timestamp: "t", errorReason: null, targetAgentId: null },
      ],
    } as never;

    const run = discussion.continueRound("gc-1", "second", seed);
    expect(continueRound).toHaveBeenCalledWith("g1", "gc-1", "second", expect.any(AbortSignal));
    stream.send("round_start", { groupConversationId: "gc-1", question: "second" });
    stream.send("group_complete", { synthesizedAnswer: "done", state: "COMPLETED" });
    await run;

    const state = discussion.getSnapshot();
    expect(state.transcript.map((e) => e.content)).toEqual(["first", "second"]);
    expect(state.roundStartIndex).toBe(1);
  });

  it("drops the state on reset, back to the shared empty state", async () => {
    const stream = feed();
    const discussion = new GroupDiscussion({ groupId: "g1", transport: transport({ discuss: () => stream.events }) });
    const run = discussion.start("q");
    discussion.reset();
    // The fake ignores the abort signal, so its late frame is the supersession test.
    stream.send("group_start", { groupConversationId: "gc-1", question: "q" });
    stream.end();
    await run;
    expect(discussion.hasStream()).toBe(false);
    expect(discussion.getSnapshot()).toBe(initialGroupStreamState);
  });

  it("keeps its state in the host's store when given one", async () => {
    const stream = feed();
    let value: ReturnType<GroupDiscussion["getSnapshot"]> | undefined;
    const store = {
      get: () => value,
      set: vi.fn((next) => (value = next)),
      remove: vi.fn(() => (value = undefined)),
      subscribe: () => () => {},
    };
    const discussion = new GroupDiscussion({ groupId: "g1", transport: transport({ discuss: () => stream.events }), store });
    const run = discussion.start("q");
    stream.send("group_start", { groupConversationId: "gc-1", question: "q" });
    stream.end();
    await run;
    expect(store.set).toHaveBeenCalled();
    expect(value?.conversationId).toBe("gc-1");
    discussion.reset();
    expect(store.remove).toHaveBeenCalled();
  });
  describe("outcomes", () => {
    it("records each turn's outcome from speaker_complete, and the round's from group_complete", async () => {
      const stream = feed();
      const discussion = new GroupDiscussion({ groupId: "g1", transport: transport({ discuss: () => stream.events }) });
      const run = discussion.start("q");
      stream.send("group_start", { groupConversationId: "gc-1", question: "q" });
      stream.send("phase_start", { phaseIndex: 0, phaseName: "Opinions", phaseType: "OPINION" });
      for (const id of ["a1", "a2", "a3", "a4"]) {
        stream.send("speaker_start", { agentId: id, displayName: id, phaseIndex: 0 });
      }
      stream.send("speaker_complete", { agentId: "a1", displayName: "a1", response: "Yes.", phaseIndex: 0, outcome: null });
      stream.send("speaker_complete", { agentId: "a2", displayName: "a2", response: null, phaseIndex: 0, outcome: "TIMEOUT" });
      stream.send("speaker_complete", { agentId: "a3", displayName: "a3", response: null, phaseIndex: 0, outcome: "ERROR" });
      stream.send("speaker_complete", { agentId: "a4", displayName: "a4", response: null, phaseIndex: 0, outcome: "SKIPPED" });
      stream.send("group_complete", {
        state: "COMPLETED",
        synthesizedAnswer: null,
        outcome: "NO_ANSWER",
        outcomeReason: "SYNTHESIS_FAILED",
      });
      await run;

      const state = discussion.getSnapshot();
      expect(state.transcript.slice(1).map((e) => [e.speakerAgentId, e.outcome, e.content])).toEqual([
        ["a1", "ANSWERED", "Yes."],
        ["a2", "TIMED_OUT", null],
        ["a3", "FAILED", null],
        ["a4", "SKIPPED", null],
      ]);
      // Every started turn closed: nobody is left "speaking".
      expect(state.activeSpeakers.size).toBe(0);
      expect(state).toMatchObject({ state: "COMPLETED", outcome: "NO_ANSWER", outcomeReason: "SYNTHESIS_FAILED" });
    });

    it("reads a turn with no content and no outcome as an abstention, not a skip", async () => {
      const stream = feed();
      const discussion = new GroupDiscussion({ groupId: "g1", transport: transport({ discuss: () => stream.events }) });
      const run = discussion.start("q");
      stream.send("group_start", { groupConversationId: "gc-1", question: "q" });
      stream.send("phase_start", { phaseIndex: 0, phaseName: "Opinions", phaseType: "OPINION" });
      stream.send("speaker_start", { agentId: "a1", displayName: "a1", phaseIndex: 0 });
      stream.send("speaker_complete", { agentId: "a1", displayName: "a1", response: null, phaseIndex: 0, outcome: null });
      stream.end();
      await run;

      const a1 = discussion.getSnapshot().transcript.find((e) => e.speakerAgentId === "a1")!;
      expect(a1).toMatchObject({ type: "ABSTAINED", outcome: "ANSWERED", content: null });
      expect(discussion.getSnapshot().activeSpeakers.size).toBe(0);
    });

    it("reads an older backend's group_complete without an outcome as none", async () => {
      const stream = feed();
      const discussion = new GroupDiscussion({ groupId: "g1", transport: transport({ discuss: () => stream.events }) });
      const run = discussion.start("q");
      stream.send("group_start", { groupConversationId: "gc-1", question: "q" });
      stream.send("group_complete", { state: "COMPLETED", synthesizedAnswer: "A." });
      await run;
      expect(discussion.getSnapshot()).toMatchObject({ outcome: null, outcomeReason: null });
    });

    it("clears the previous round's outcome when a new round starts", async () => {
      const first = feed();
      const second = feed();
      const discussion = new GroupDiscussion({
        groupId: "g1",
        transport: transport({ discuss: () => first.events, continueRound: () => second.events }),
      });
      const run = discussion.start("q");
      first.send("group_start", { groupConversationId: "gc-1", question: "q" });
      first.send("group_complete", { state: "COMPLETED", synthesizedAnswer: null, outcome: "FAILED", outcomeReason: "NO_MEMBER_ANSWERED" });
      await run;

      const next = discussion.continueRound("gc-1", "again");
      expect(discussion.getSnapshot()).toMatchObject({ outcome: null, outcomeReason: null, state: "IN_PROGRESS" });
      second.end();
      await next;
    });
  });

  describe("closed turns stay closed", () => {
    it("does not reopen a stored timed-out turn when the next round's same member and phase complete", async () => {
      const stream = feed();
      const discussion = new GroupDiscussion({
        groupId: "g1",
        transport: transport({ continueRound: () => stream.events }),
      });
      const timedOut = {
        speakerAgentId: "a1",
        speakerDisplayName: "a1",
        content: null,
        phaseIndex: 0,
        phaseName: "Opinions",
        type: "OPINION" as const,
        timestamp: "2026-11-20T10:00:00Z",
        errorReason: "Timeout after 60s",
        targetAgentId: null,
        outcome: "TIMED_OUT" as const,
      };
      const seed = {
        id: "gc-1",
        transcript: [timedOut],
        roundStartTranscriptIndex: 0,
      } as unknown as Parameters<typeof discussion.continueRound>[2];
      const run = discussion.continueRound("gc-1", "again", seed);
      stream.send("round_start", { groupConversationId: "gc-1", round: 2, question: "again", phaseCount: 1 });
      stream.send("phase_start", { phaseIndex: 0, phaseName: "Opinions", phaseType: "OPINION" });
      stream.send("speaker_start", { agentId: "a1", displayName: "a1", phaseIndex: 0 });
      stream.send("speaker_complete", { agentId: "a1", displayName: "a1", response: "Now yes.", phaseIndex: 0 });
      stream.send("group_complete", { state: "COMPLETED", synthesizedAnswer: null, outcome: "ANSWERED" });
      await run;

      const a1 = discussion.getSnapshot().transcript.filter((e) => e.speakerAgentId === "a1");
      expect(a1.map((e) => [e.outcome, e.content, e.errorReason])).toEqual([
        ["TIMED_OUT", null, "Timeout after 60s"],
        ["ANSWERED", "Now yes.", null],
      ]);
    });
  });

  it("a 202 for a discussion followed without a stream creates no stream state", async () => {
    const cancel = vi.fn().mockResolvedValue({ status: 202, data: { state: "IN_PROGRESS" } });
    const discussion = new GroupDiscussion({ groupId: "g1", transport: transport({ cancel }) });
    await expect(discussion.cancel("gc-other")).resolves.toBe("stopping");
    expect(discussion.hasStream()).toBe(false);
  });

  describe("cancel answers", () => {
    it("on 202 keeps the stream open as stopping, until the stream says how it ended", async () => {
      const stream = feed();
      const cancel = vi.fn().mockResolvedValue({ status: 202, data: { state: "IN_PROGRESS" } });
      const discussion = new GroupDiscussion({ groupId: "g1", transport: transport({ discuss: () => stream.events, cancel }) });
      const run = discussion.start("q");
      stream.send("group_start", { groupConversationId: "gc-1", question: "q" });
      stream.send("phase_start", { phaseIndex: 0, phaseName: "Opinions", phaseType: "OPINION" });
      stream.send("speaker_start", { agentId: "a1", displayName: "a1", phaseIndex: 0 });
      await tick();

      await expect(discussion.cancel()).resolves.toBe("stopping");
      // Not claimed as CANCELLED, and still following the run.
      expect(discussion.getSnapshot()).toMatchObject({ state: "IN_PROGRESS", isStreaming: true, stopping: true });

      // The released turn is closed, then the run reports its end.
      stream.send("speaker_complete", { agentId: "a1", displayName: "a1", response: null, phaseIndex: 0, outcome: "SKIPPED" });
      stream.send("cancelled", { reason: "user", cancelledBy: "me" });
      await run;
      const state = discussion.getSnapshot();
      expect(state).toMatchObject({ state: "CANCELLED", isStreaming: false, stopping: false });
      expect(state.transcript.find((e) => e.speakerAgentId === "a1")?.outcome).toBe("SKIPPED");
    });

    it("on 202 for a Stop pressed before group_start, keeps reading the stream", async () => {
      const stream = feed();
      const cancel = vi.fn().mockResolvedValue({ status: 202, data: { state: "IN_PROGRESS" } });
      const discussion = new GroupDiscussion({ groupId: "g1", transport: transport({ discuss: () => stream.events, cancel }) });
      const run = discussion.start("q");
      await expect(discussion.cancel()).resolves.toBe("pending");

      stream.send("group_start", { groupConversationId: "gc-1", question: "q" });
      await tick();
      expect(cancel).toHaveBeenCalledWith("g1", "gc-1");
      expect(discussion.getSnapshot()).toMatchObject({ isStreaming: true, stopping: true, cancelRequested: false });

      stream.send("group_complete", { state: "COMPLETED", synthesizedAnswer: "Done first.", outcome: "ANSWERED" });
      await run;
      // It finished before the Stop took effect: that is what the stream says.
      expect(discussion.getSnapshot()).toMatchObject({ state: "COMPLETED", stopping: false, outcome: "ANSWERED" });
    });

    it("on 200 with a paused (non-terminal) state reads it as stopping, and never writes that state", async () => {
      const stream = feed();
      const cancel = vi.fn().mockResolvedValue({ status: 200, data: { state: "AWAITING_HUMAN_INPUT" } });
      const discussion = new GroupDiscussion({ groupId: "g1", transport: transport({ discuss: () => stream.events, cancel }) });
      const run = discussion.start("q");
      stream.send("group_start", { groupConversationId: "gc-1", question: "q" });
      await tick();

      await expect(discussion.cancel()).resolves.toBe("stopping");
      expect(discussion.getSnapshot()).toMatchObject({ state: "IN_PROGRESS", isStreaming: true, stopping: true });

      stream.send("cancelled", { reason: "user" });
      await run;
      expect(discussion.getSnapshot()).toMatchObject({ state: "CANCELLED", stopping: false });
    });

    it("on 200 with CANCELLED closes the stream as cancelled", async () => {
      const stream = feed();
      const cancel = vi.fn().mockResolvedValue({ status: 200, data: { state: "CANCELLED" } });
      const discussion = new GroupDiscussion({ groupId: "g1", transport: transport({ discuss: () => stream.events, cancel }) });
      const run = discussion.start("q");
      stream.send("group_start", { groupConversationId: "gc-1", question: "q" });
      await tick();

      await expect(discussion.cancel()).resolves.toBe("cancelled");
      expect(discussion.getSnapshot()).toMatchObject({ state: "CANCELLED", isStreaming: false });
      stream.end();
      await run;
    });

    it("a 202 that lands after a continuation of the same discussion leaves the new round alone", async () => {
      const first = feed();
      const second = feed();
      let answer: (value: unknown) => void = () => {};
      const cancel = vi.fn().mockReturnValue(new Promise((resolve) => (answer = resolve)));
      const discussion = new GroupDiscussion({
        groupId: "g1",
        transport: transport({ discuss: () => first.events, continueRound: () => second.events, cancel }),
      });
      const run = discussion.start("q");
      first.send("group_start", { groupConversationId: "gc-1", question: "q" });
      await tick();

      // Stop is sent, the round finishes before its answer arrives, and the
      // discussion is continued — same conversation id, a new stream.
      const stopping = discussion.cancel();
      first.send("group_complete", { state: "COMPLETED", synthesizedAnswer: "Done.", outcome: "ANSWERED" });
      await run;
      const next = discussion.continueRound("gc-1", "more");
      second.send("round_start", { groupConversationId: "gc-1", question: "more" });
      await tick();

      answer({ status: 202, data: { state: "IN_PROGRESS" } });
      await expect(stopping).resolves.toBe("stopping");
      // That round's server leg never received the Stop: it is not "stopping".
      expect(discussion.getSnapshot()).toMatchObject({ conversationId: "gc-1", isStreaming: true, stopping: false });

      second.send("group_complete", { state: "COMPLETED", synthesizedAnswer: "More.", outcome: "ANSWERED" });
      await next;
    });

    it("an answer that lands after a continuation has itself ended does not overwrite how it ended", async () => {
      const first = feed();
      const second = feed();
      let answer: (value: unknown) => void = () => {};
      const cancel = vi.fn().mockReturnValue(new Promise((resolve) => (answer = resolve)));
      const discussion = new GroupDiscussion({
        groupId: "g1",
        transport: transport({ discuss: () => first.events, continueRound: () => second.events, cancel }),
      });
      const run = discussion.start("q");
      first.send("group_start", { groupConversationId: "gc-1", question: "q" });
      await tick();

      // Stop is sent under round 1, which then finishes; round 2 runs and
      // finishes too — all before the answer to round 1's Stop arrives.
      const stopping = discussion.cancel();
      first.send("group_complete", { state: "COMPLETED", synthesizedAnswer: "Done.", outcome: "ANSWERED" });
      await run;
      const next = discussion.continueRound("gc-1", "more");
      second.send("round_start", { groupConversationId: "gc-1", question: "more" });
      second.send("group_complete", { state: "COMPLETED", synthesizedAnswer: null, outcome: "NO_ANSWER" });
      await next;

      answer({ status: 200, data: { state: "COMPLETED", outcome: "ANSWERED" } });
      await expect(stopping).resolves.toBe("alreadyEnded");
      expect(discussion.getSnapshot()).toMatchObject({ conversationId: "gc-1", state: "COMPLETED", outcome: "NO_ANSWER" });
    });

    it("an answer that lands after its own stream ended, with no newer round, is still applied", async () => {
      const stream = feed();
      let answer: (value: unknown) => void = () => {};
      const cancel = vi.fn().mockReturnValue(new Promise((resolve) => (answer = resolve)));
      const discussion = new GroupDiscussion({ groupId: "g1", transport: transport({ discuss: () => stream.events, cancel }) });
      const run = discussion.start("q");
      stream.send("group_start", { groupConversationId: "gc-1", question: "q" });
      await tick();

      const stopping = discussion.cancel();
      stream.end();
      await run;

      answer({ status: 200, data: { state: "CANCELLED" } });
      await expect(stopping).resolves.toBe("cancelled");
      expect(discussion.getSnapshot()).toMatchObject({ state: "CANCELLED", isStreaming: false });
    });

    it("on 200 with a finished state reads how it ended instead of claiming CANCELLED", async () => {
      const stream = feed();
      const cancel = vi.fn().mockResolvedValue({
        status: 200,
        data: { state: "COMPLETED", outcome: "NO_ANSWER", outcomeReason: "SYNTHESIS_NOT_RUN" },
      });
      const discussion = new GroupDiscussion({ groupId: "g1", transport: transport({ discuss: () => stream.events, cancel }) });
      const run = discussion.start("q");
      stream.send("group_start", { groupConversationId: "gc-1", question: "q" });
      await tick();

      await expect(discussion.cancel()).resolves.toBe("alreadyEnded");
      expect(discussion.getSnapshot()).toMatchObject({
        state: "COMPLETED",
        isStreaming: false,
        outcome: "NO_ANSWER",
        outcomeReason: "SYNTHESIS_NOT_RUN",
      });
      stream.end();
      await run;
    });
  });
});
