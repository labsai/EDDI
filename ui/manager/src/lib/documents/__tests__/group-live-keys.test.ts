import { describe, it, expect } from "vitest";
import { readFileSync } from "node:fs";
import { resolve } from "node:path";
import { GROUP_DOCUMENT_SPLIT_LIVE_KEYS, isLiveGroupSplitKey } from "@eddi/app-kit/lib/group-live-keys";

// Resolved from this file (`import.meta.url` is an http:// URL under vitest).
const VALIDATOR_JAVA = resolve(
  __dirname,
  "../../../../../../src/main/java/ai/labs/eddi/configs/groups/DocumentSplitConfigValidator.java",
);

/**
 * The string literals of the backend's `LIVE_KEYS = Set.of(…)`. The set closes
 * on a line of its own (`\n    );`) after a comment, so the search for the end
 * must not stop at the first `");"` — that one is past `ENUM_VALUES`, whose
 * `BID` and `HIERARCHICAL` would then count as live.
 */
function backendGroupSplitLiveKeys(java = readFileSync(VALIDATOR_JAVA, "utf-8")): Set<string> {
  const start = java.indexOf("LIVE_KEYS = Set.of(");
  expect(start, "LIVE_KEYS declaration not found in DocumentSplitConfigValidator.java").toBeGreaterThan(0);
  const rest = java.slice(start);
  const end = rest.search(/\n\s*\);/);
  expect(end, "end of LIVE_KEYS not found").toBeGreaterThan(0);
  const withoutComments = rest.slice(0, end).replace(/\/\/[^\n]*/g, "");
  return new Set([...withoutComments.matchAll(/"([^"]+)"/g)].map((m) => m[1] as string));
}

describe("group documentSplit live keys", () => {
  it("reads the backend set and nothing after it", () => {
    const backend = backendGroupSplitLiveKeys();
    expect(backend.has("enabled")).toBe(true);
    expect(backend.has("retryOnOtherMember")).toBe(true);
    // ENUM_VALUES and AT_LEAST_ONE follow the set in the same file.
    expect(backend.has("BID")).toBe(false);
    expect(backend.has("HIERARCHICAL")).toBe(false);
    expect(backend.has("merge.maxInputTokens")).toBe(false);
    expect(backend.has("assign")).toBe(false);
  });

  it("lists only keys the backend accepts — no control for a key the server refuses", () => {
    const backend = backendGroupSplitLiveKeys();
    const notLive = [...GROUP_DOCUMENT_SPLIT_LIVE_KEYS].filter((k) => !backend.has(k));
    expect(notLive).toEqual([]);
  });

  it("offers neither BID nor HIERARCHICAL", () => {
    expect(isLiveGroupSplitKey("assign", "BID")).toBe(false);
    expect(isLiveGroupSplitKey("merge.strategy", "HIERARCHICAL")).toBe(false);
    expect(isLiveGroupSplitKey("merge.maxInputTokens")).toBe(false);
  });

  it("reads path=VALUE entries as value restrictions, and ROLE: as every role", () => {
    expect(isLiveGroupSplitKey("assign")).toBe(true);
    expect(isLiveGroupSplitKey("assign", "ROUND_ROBIN")).toBe(true);
    expect(isLiveGroupSplitKey("assign", "ROLE:Reviewer")).toBe(true);
    expect(isLiveGroupSplitKey("merge.strategy", "CONCATENATE")).toBe(true);
    expect(isLiveGroupSplitKey("onUnitFailure", "FAIL")).toBe(true);
    expect(isLiveGroupSplitKey("split.strategy")).toBe(false);
  });
});
