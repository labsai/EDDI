import { describe, it, expect } from "vitest";
import { applyChangedFields, changedAgentFields, isAgentDraftDirty, rebaseAgentDraft, withHitlField } from "@/lib/agent-draft";
import type { Agent } from "@eddi/app-kit/lib/api/agents";

describe("agent draft", () => {
  const stored: Agent = {
    description: "stored",
    capabilities: [{ skill: "a", confidence: "high" }],
    hitlConfig: { timeoutPolicy: "WAIT_INDEFINITELY" },
  };

  it("is clean with no draft, or with a draft equal to what is stored", () => {
    expect(isAgentDraftDirty(null, stored)).toBe(false);
    expect(isAgentDraftDirty({ ...stored }, stored)).toBe(false);
  });

  it("ignores key order — a block removed and put back is not a change", () => {
    const { hitlConfig, ...rest } = stored;
    const reordered = { ...rest, hitlConfig } as Agent;
    expect(isAgentDraftDirty(reordered, stored)).toBe(false);
  });

  it("names the top-level fields a draft changes", () => {
    const draft: Agent = { ...stored, description: "edited" };
    delete draft.hitlConfig;
    expect([...changedAgentFields(draft, stored)].sort()).toEqual(["description", "hitlConfig"]);
    expect(isAgentDraftDirty(draft, stored)).toBe(true);
  });

  it("applies an edit built from an older render without undoing the edit before it", () => {
    const rendered = stored;
    const latest: Agent = { ...stored, description: "edited first" };
    const next: Agent = { ...rendered, capabilities: [] };

    expect(applyChangedFields(latest, rendered, next)).toEqual({
      ...stored,
      description: "edited first",
      capabilities: [],
    });
  });

  it("carries a draft's edits onto a newer stored version (conflict rebase)", () => {
    const newer: Agent = { ...stored, description: "edited elsewhere" };
    const draft: Agent = { ...stored, hitlConfig: { timeoutPolicy: "ABORT" } };

    expect(applyChangedFields(newer, stored, draft)).toEqual({
      ...stored,
      description: "edited elsewhere",
      hitlConfig: { timeoutPolicy: "ABORT" },
    });
  });
});

describe("rebaseAgentDraft", () => {
  const agent = (hitlConfig?: Record<string, unknown>, rest: Record<string, unknown> = {}) =>
    ({ workflows: [], ...rest, ...(hitlConfig && { hitlConfig }) }) as Agent;

  it("takes each hitlConfig field from whoever changed it, reading null as absent", () => {
    const base = agent({ approvalTimeout: "PT1M", review: { a: 1 } });
    const mine = agent({ approvalTimeout: "PT1M", review: { a: 2 }, pauseReason: null });
    const theirs = agent({ review: { a: 1 }, toolApprovals: { requireApproval: ["*"] } });
    const result = rebaseAgentDraft(theirs, base, mine);
    expect(result.conflicts).toEqual([]);
    expect(result.draft.hitlConfig).toEqual({ review: { a: 2 }, toolApprovals: { requireApproval: ["*"] } });
  });

  it("does not count a nested null as a change", () => {
    const base = agent({ review: { a: 1 } });
    const result = rebaseAgentDraft(agent({ review: { a: 2 } }), base, agent({ review: { a: 1, approvalCategory: null } }));
    expect(result.conflicts).toEqual([]);
    expect(result.draft.hitlConfig).toEqual({ review: { a: 2 } });
  });

  it("reports a field both changed differently, not one both changed alike", () => {
    const base = agent({ onRejection: "SKIP", pauseReason: "a" });
    const mine = agent({ onRejection: "REVISE", pauseReason: "mine" });
    const theirs = agent({ onRejection: "REVISE", pauseReason: "theirs" });
    expect(rebaseAgentDraft(theirs, base, mine).conflicts).toEqual([{ field: "pauseReason", mine: "mine", theirs: "theirs" }]);
  });

  it("does not drop a block somebody else added while this one added its own", () => {
    const result = rebaseAgentDraft(agent({ toolApprovals: {} }), agent(), agent({ review: {} }));
    expect(result.draft.hitlConfig).toEqual({ toolApprovals: {}, review: {} });
    expect(result.conflicts).toEqual([]);
  });

  it("asks before removing a field somebody else changed, and removes the emptied block", () => {
    const base = agent({ review: { a: 1 } });
    expect(rebaseAgentDraft(agent({ review: { a: 2 } }), base, agent()).conflicts).toEqual([
      { field: "review", mine: undefined, theirs: { a: 2 } },
    ]);
    expect(rebaseAgentDraft(agent({ review: { a: 1 } }), base, agent()).draft).not.toHaveProperty("hitlConfig");
  });

  it("takes the newer block when the draft's is another reference to the same content", () => {
    const result = rebaseAgentDraft(agent({ review: { a: 9 } }), agent({ review: {} }), agent({ review: {} }, { description: "d" }));
    expect(result.draft).toEqual({ workflows: [], description: "d", hitlConfig: { review: { a: 9 } } });
  });

  it("sets and removes one field", () => {
    expect(withHitlField(agent({ a: 1 }), "b", 2).hitlConfig).toEqual({ a: 1, b: 2 });
    expect(withHitlField(agent({ a: 1 }), "a", undefined)).not.toHaveProperty("hitlConfig");
  });
});
