/* ──────────────────────────────────────────────
   Rebuilding a transcript from the REAL snapshot wire shape
   ────────────────────────────────────────────── */

import { describe, it, expect } from "vitest";
import { outputsCarryStepIndexes, stepTimestamp, stepsToMessages } from "./snapshot";

/**
 * Fixtures below use the shape the backend actually sends —
 * SimpleConversationMemorySnapshot.SimpleConversationStep, which is
 * `{ conversationStep: [{key, value, ...}], timestamp }`.
 *
 * The old fixtures invented `{ input, output }`, a shape the backend cannot
 * produce (ConversationMemoryUtilities only ever pushes ConversationStepData
 * with keys "input:initial", "output*", "quickReplies*", "actions*"). Tests
 * built on the invention passed while the product wiped the transcript.
 */
const step = (data: Array<{ key: string; value: unknown }>) => ({
  conversationStep: data,
  timestamp: "2026-07-21T10:00:00Z",
});

describe("outputsCarryStepIndexes", () => {
  it("trusts output positions when the steps agree in length or are absent", () => {
    expect(outputsCarryStepIndexes([{}, {}], [{}, {}])).toBe(true);
    expect(outputsCarryStepIndexes([{}, {}], undefined)).toBe(true);
    expect(outputsCarryStepIndexes([{}, {}], [])).toBe(true);
  });

  it("does not trust them when the lists disagree, or when there are no outputs", () => {
    expect(outputsCarryStepIndexes([{}, {}], [{}, {}, {}])).toBe(false);
    expect(outputsCarryStepIndexes([], [{}])).toBe(false);
    expect(outputsCarryStepIndexes(null, null)).toBe(false);
  });
});

describe("stepTimestamp", () => {
  // The backend sends epoch milliseconds; a restored transcript showed every
  // message at the time of the read instead.
  it("reads epoch milliseconds and ISO strings, else falls back to the read time", () => {
    expect(stepTimestamp({ timestamp: 1797671837853 }, 5)).toBe(1797671837853);
    expect(stepTimestamp({ timestamp: "1797671837853" }, 5)).toBe(1797671837853);
    expect(stepTimestamp({ timestamp: "2026-07-21T10:00:00Z" }, 5)).toBe(Date.parse("2026-07-21T10:00:00Z"));
    expect(stepTimestamp({ timestamp: "garbage" }, 5)).toBe(5);
    expect(stepTimestamp({}, 5)).toBe(5);
    expect(stepTimestamp(undefined, 5)).toBe(5);
  });

  it("stamps restored messages with their step's time", () => {
    const msgs = stepsToMessages([
      { conversationStep: [{ key: "input:initial", value: "early" }], timestamp: 1000 },
      { conversationStep: [{ key: "input:initial", value: "late" }, { key: "output:text", value: [{ type: "text", text: "reply" }] }], timestamp: 2000 },
    ]);
    expect(msgs.map((m) => m.timestamp)).toEqual([1000, 2000, 2000]);
  });
});

describe("stepsToMessages", () => {
  it("maps input:initial to a user message", () => {
    const msgs = stepsToMessages([step([{ key: "input:initial", value: "hello" }])]);

    expect(msgs).toHaveLength(1);
    expect(msgs[0]).toMatchObject({ role: "user", content: "hello" });
  });

  it("maps an output entry to an agent message", () => {
    const msgs = stepsToMessages([
      step([{ key: "output:text:MyPackage:1", value: ["Hi there"] }]),
    ]);

    expect(msgs).toHaveLength(1);
    expect(msgs[0]).toMatchObject({ role: "agent", content: "Hi there" });
  });

  it("keeps user input before the agent reply within a step", () => {
    const msgs = stepsToMessages([
      step([
        { key: "input:initial", value: "what is 2+2" },
        { key: "output:text:P:1", value: ["4"] },
      ]),
    ]);

    expect(msgs.map((m) => [m.role, m.content])).toEqual([
      ["user", "what is 2+2"],
      ["agent", "4"],
    ]);
  });

  it("handles an output value that is a bare string rather than a list", () => {
    // HITL writes its placeholder as a raw String.
    const msgs = stepsToMessages([
      step([{ key: "output", value: "Waiting for approval." }]),
    ]);

    expect(msgs[0]).toMatchObject({ role: "agent", content: "Waiting for approval." });
  });

  it("reads object-shaped output items", () => {
    const msgs = stepsToMessages([
      step([{ key: "output:text:P:1", value: [{ type: "text", text: "Hello!" }] }]),
    ]);

    expect(msgs[0]).toMatchObject({ role: "agent", content: "Hello!" });
  });

  it("ignores actions and quickReplies — they are not transcript content", () => {
    const msgs = stepsToMessages([
      step([
        { key: "actions", value: ["CONVERSATION_END"] },
        { key: "quickReplies:P:1", value: [{ value: "Yes" }] },
        { key: "input:initial", value: "bye" },
      ]),
    ]);

    expect(msgs.map((m) => m.content)).toEqual(["bye"]);
  });

  it("preserves step order across multiple steps", () => {
    const msgs = stepsToMessages([
      step([{ key: "input:initial", value: "first" }]),
      step([{ key: "input:initial", value: "second" }]),
    ]);

    expect(msgs.map((m) => m.content)).toEqual(["first", "second"]);
  });

  it("returns an empty list for the invented {input, output} shape", () => {
    // Guards against reintroducing the fictional shape: it must yield nothing,
    // so callers can detect the mismatch instead of silently rendering blanks.
    const msgs = stepsToMessages([
      { input: "hi", output: "there" } as never,
    ]);

    expect(msgs).toEqual([]);
  });

  it("tolerates a missing or empty conversationStep array", () => {
    expect(stepsToMessages([{ timestamp: "t" }])).toEqual([]);
    expect(stepsToMessages(undefined)).toEqual([]);
    expect(stepsToMessages([])).toEqual([]);
  });

  it("skips blank output text", () => {
    const msgs = stepsToMessages([step([{ key: "output", value: ["", "   "] }])]);

    expect(msgs).toEqual([]);
  });
});

describe("stepsToMessages — secret turns must never be re-rendered in clear", () => {
  it("masks a turn the backend marks secret, even after a reload", () => {
    // input:initial is stored raw. The turn output's `input` is the display
    // copy — "<secret input>" for a secretInput turn — and is the only thing a
    // fresh page (with no session memory of what was secret) can go by.
    const msgs = stepsToMessages(
      [
        step([{ key: "input:initial", value: "hello" }]),
        step([{ key: "input:initial", value: "sk-live-123" }]),
      ],
      new Set(),
      [{ input: "hello" }, { input: "<secret input>" }],
    );

    expect(msgs.map((m) => m.content)).toEqual(["hello", "●●●●●●●●"]);
  });

  it("renders image output items as images, not text", () => {
    const msgs = stepsToMessages([
      step([
        {
          key: "output:image:P:1",
          value: [{ type: "image", uri: "https://cdn.example/x.png", alt: "X" }],
        },
      ]),
    ]);

    expect(msgs).toHaveLength(1);
    expect(msgs[0]!.images).toEqual([{ uri: "https://cdn.example/x.png", alt: "X" }]);
  });

  it("masks a user input the caller knows was sent as a secret", () => {
    // The session's own record still covers a backend that does not send the
    // turn output's `input` key.
    const msgs = stepsToMessages(
      [step([{ key: "input:initial", value: "hunter2" }])],
      new Set(["hunter2"]),
    );

    expect(msgs[0]!.content).toBe("●●●●●●●●");
    expect(msgs.some((m) => m.content.includes("hunter2"))).toBe(false);
  });

  it("does not pair steps with outputs when a drifted snapshot's lists differ in length", () => {
    // Three steps, two outputs: index 1 of the outputs is not the turn at step
    // index 1, so its "<secret input>" marker must not mask that ordinary
    // message. The backend's read-time masking pairs under the same condition.
    const msgs = stepsToMessages(
      [
        step([{ key: "input:initial", value: "hello" }]),
        step([{ key: "input:initial", value: "what is 2+2" }]),
        step([{ key: "input:initial", value: "<secret input>" }]),
      ],
      new Set(),
      [{ input: "hello" }, { input: "<secret input>" }],
    );

    // The secret turn is still masked from its own step: the engine masks
    // input:initial itself, whatever the pairing.
    expect(msgs.map((m) => m.content)).toEqual(["hello", "what is 2+2", "●●●●●●●●"]);
  });

  it("leaves ordinary input untouched", () => {
    const msgs = stepsToMessages(
      [step([{ key: "input:initial", value: "what is 2+2" }])],
      new Set(["hunter2"]),
    );

    expect(msgs[0]!.content).toBe("what is 2+2");
  });

  it("masks the backend placeholder after a reload, without the session set", () => {
    // Simulated reload: a fresh page has an empty secretTexts set, but the
    // backend now persists input:initial as "<secret input>" for a secret turn.
    // The transcript must show the mask, never the raw placeholder token, and of
    // course never the secret.
    const msgs = stepsToMessages(
      [step([{ key: "input:initial", value: "<secret input>" }])],
      new Set(),
    );

    expect(msgs).toHaveLength(1);
    expect(msgs[0]).toMatchObject({ role: "user", content: "●●●●●●●●" });
    expect(msgs.some((m) => m.content.includes("<secret input>"))).toBe(false);
  });
});
