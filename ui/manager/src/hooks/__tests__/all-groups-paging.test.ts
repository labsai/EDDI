import { describe, it, expect } from "vitest";
import { allGroupsNextPage } from "@eddi/app-kit/hooks/use-groups";
import type { EnrichedGroupPage } from "@eddi/app-kit/lib/api/groups";

const page = (...rawResources: string[]): EnrichedGroupPage => ({ groups: [], rawResources });

describe("allGroupsNextPage", () => {
  it("goes on when a full raw page holds only new versions of groups already seen", () => {
    const first = page("g/a?version=1", "g/a?version=2");
    const second = page("g/a?version=3", "g/a?version=4");
    expect(allGroupsNextPage(second, [first, second])).toBe(2);
  });

  it("ends on an empty page", () => {
    expect(allGroupsNextPage(page(), [page("g/a?version=1"), page()])).toBeUndefined();
  });

  it("ends when a page repeats the previous one (a server that ignored the index)", () => {
    const first = page("g/a?version=1");
    expect(allGroupsNextPage(page("g/a?version=1"), [first, page("g/a?version=1")])).toBeUndefined();
  });
});
