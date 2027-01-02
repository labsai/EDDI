import { describe, it, expect } from "vitest";
import {
  newWatchSettings,
  nextSourceId,
  patchBlock,
  watchProblems,
  watchUrlProblem,
  type WatchSettings,
} from "@/lib/watch-channel";
import { safeHttpUrl } from "@eddi/app-kit/lib/safe-url";

const valid: WatchSettings = { sources: [{ id: "a", url: "https://example.org/feed" }] };

describe("safeHttpUrl", () => {
  it("links only http and https addresses", () => {
    expect(safeHttpUrl("https://example.org/a b")).toBe("https://example.org/a%20b");
    expect(safeHttpUrl("HTTP://example.org")).toBe("http://example.org/");
    for (const bad of ["javascript:alert(1)", " JavaScript:alert(1)", "data:text/html,x", "/relative", "ftp://x", "", null, undefined]) {
      expect(safeHttpUrl(bad)).toBeNull();
    }
  });
});

describe("watchUrlProblem", () => {
  it("refuses what the backend refuses", () => {
    expect(watchUrlProblem("")).toBe("required");
    expect(watchUrlProblem("ftp://example.org")).toBe("notHttp");
    expect(watchUrlProblem("https://user:pw@example.org/")).toBe("userInfo");
    expect(watchUrlProblem("https://example.org/?API_KEY=1")).toBe("credentialQuery");
    expect(watchUrlProblem("https://example.org/${vault:x}")).toBe("reference");
    expect(watchUrlProblem(`https://example.org/${"a".repeat(2048)}`)).toBe("tooLong");
    expect(watchUrlProblem("https://example.org/feed?page=2")).toBeNull();
  });
});

describe("watchProblems", () => {
  it("accepts the smallest settings and every lower-case enum", () => {
    expect(watchProblems(valid)).toEqual([]);
    expect(watchProblems({ ...valid, firstRun: "latest", events: ["new", "changed"], delivery: { mode: "per_item" } })).toEqual([]);
  });

  it("flags limits, ids and events", () => {
    expect(watchProblems({}).map((p) => p.code)).toEqual(["noSources"]);
    const codes = watchProblems({
      pollSeconds: 299,
      sources: [{ id: "A", url: "https://a.example" }, { id: "b", url: "https://a.example", tags: ["x".repeat(51)] }, { id: "b", url: "x" }],
      events: ["CHANGED"],
      delivery: { maxItems: 51 },
      limits: { maxItemsPerPoll: 201, maxDeliveriesPerDay: 0, dailyCostBudgetUsd: -1 },
      filter: { maxAgeHours: 8761, includeAny: [""] },
      inputTemplate: "x".repeat(4001),
    }).map((p) => p.code);
    expect(codes).toEqual(expect.arrayContaining(["range", "sourceId", "tags", "sourceIdTwice", "sourceUrl", "events", "budget", "terms", "templateTooLong"]));
    expect(codes.filter((c) => c === "range")).toHaveLength(5);
  });
});

describe("helpers", () => {
  it("drops an emptied block and keeps unknown keys", () => {
    expect(patchBlock({ a: 1 } as Record<string, unknown>, { a: undefined })).toBeUndefined();
    expect(patchBlock({ a: 1, later: true } as Record<string, unknown>, { a: 2 })).toEqual({ a: 2, later: true });
  });

  it("offers a free source id and an empty first source", () => {
    expect(nextSourceId([{ id: "source-2", url: "" }])).toBe("source-3");
    expect(newWatchSettings().sources).toEqual([{ id: "source-1", url: "" }]);
  });
});
