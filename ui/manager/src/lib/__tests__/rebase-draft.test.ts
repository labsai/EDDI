import { describe, it, expect } from "vitest";
import { rebaseList, rebaseRecord } from "@/lib/rebase-draft";

describe("rebaseRecord", () => {
  it("keeps the fields the user changed and takes every other one as now stored", () => {
    const base = { a: "1", b: "1", c: "1" };
    const draft = { a: "2", b: "1", c: "1" };
    const stored = { a: "1", b: "9", c: "1" };
    expect(rebaseRecord(draft, base, stored)).toEqual({ a: "2", b: "9", c: "1" });
  });

  it("keeps a field the user removed removed, and one they added added", () => {
    const base: Record<string, string> = { a: "1", b: "1" };
    const draft: Record<string, string> = { b: "1", c: "3" };
    const stored: Record<string, string> = { a: "1", b: "1", d: "4" };
    expect(rebaseRecord(draft, base, stored)).toEqual({ b: "1", c: "3", d: "4" });
  });
});

describe("rebaseList", () => {
  const key = (t: { name: string }) => t.name;

  it("re-applies an edited item's changed fields to the item the newer version stores", () => {
    const base = [{ name: "a", policy: "actions", tools: [] as string[] }];
    const draft = [{ name: "a", policy: "everyTurn", tools: [] as string[] }];
    const stored = [{ name: "a", policy: "actions", tools: ["lookup"] }, { name: "b", policy: "none", tools: [] }];
    expect(rebaseList(draft, base, stored, key)).toEqual([
      { name: "a", policy: "everyTurn", tools: ["lookup"] },
      { name: "b", policy: "none", tools: [] },
    ]);
  });

  it("drops an edit to an item the newer version no longer has", () => {
    const base = [{ name: "gone", policy: "none" }];
    const draft = [{ name: "gone", policy: "actions" }];
    expect(rebaseList(draft, base, [], key)).toEqual([]);
  });
});
