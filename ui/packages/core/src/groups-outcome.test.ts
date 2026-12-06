import { describe, expect, it } from "vitest";
import { discussionVerdict, entryTurnOutcome, isUnansweredEntry, isUnansweredOutcome } from "./groups";

describe("entryTurnOutcome", () => {
  it("takes the entry's own outcome first — a timed-out OPINION turn is not an answer", () => {
    expect(entryTurnOutcome({ type: "OPINION", content: null, outcome: "TIMED_OUT" })).toBe("TIMED_OUT");
    expect(entryTurnOutcome({ type: "CRITIQUE", content: null, outcome: "FAILED" })).toBe("FAILED");
    expect(entryTurnOutcome({ type: "OPINION", content: "Yes.", outcome: "ANSWERED" })).toBe("ANSWERED");
  });

  it("derives a legacy entry's outcome from its type, as the backend does", () => {
    expect(entryTurnOutcome({ type: "SKIPPED", content: null })).toBe("SKIPPED");
    expect(entryTurnOutcome({ type: "ERROR", content: null })).toBe("FAILED");
    expect(entryTurnOutcome({ type: "OPINION", content: "Yes.", outcome: null })).toBe("ANSWERED");
  });

  it("keeps an abstention and an open live placeholder out of the failures", () => {
    expect(isUnansweredEntry({ type: "ABSTAINED", content: null, outcome: "ANSWERED" })).toBe(false);
    expect(isUnansweredEntry({ type: "OPINION", content: null })).toBe(false);
  });

  it("reads an unknown outcome without content as not answered", () => {
    expect(entryTurnOutcome({ type: "OPINION", content: null, outcome: "WITHDRAWN" })).toBe("FAILED");
    expect(entryTurnOutcome({ type: "OPINION", content: "Yes.", outcome: "WITHDRAWN" })).toBe("ANSWERED");
  });
});

describe("discussionVerdict", () => {
  it("is null without an outcome (running, cancelled, legacy document)", () => {
    expect(discussionVerdict(null, null)).toBeNull();
    expect(discussionVerdict(undefined)).toBeNull();
  });

  it("lets the outcome decide and the reason only qualify it", () => {
    expect(discussionVerdict("ANSWERED", null)).toEqual({ kind: "answered", reason: null });
    expect(discussionVerdict("ANSWERED", "TURN_LIMIT_REACHED")).toEqual({ kind: "answeredCutShort", reason: "TURN_LIMIT_REACHED" });
    expect(discussionVerdict("ANSWERED", "COST_CEILING_REACHED")?.kind).toBe("answeredCutShort");
    expect(discussionVerdict("NO_ANSWER", "TURN_LIMIT_REACHED")).toEqual({ kind: "noAnswer", reason: "TURN_LIMIT_REACHED" });
    expect(discussionVerdict("FAILED", "DISCUSSION_ERROR")).toEqual({ kind: "failed", reason: "DISCUSSION_ERROR" });
  });

  it("names NO_ANSWER and FAILED as unanswered, nothing else", () => {
    expect(isUnansweredOutcome("NO_ANSWER")).toBe(true);
    expect(isUnansweredOutcome("FAILED")).toBe(true);
    expect(isUnansweredOutcome("ANSWERED")).toBe(false);
    expect(isUnansweredOutcome(null)).toBe(false);
  });
});
