import { describe, it, expect, vi } from "vitest";
import {
  groupGroupsByName,
  isHumanInputAcknowledgement,
  parseGroupResourceUri,
  type GroupConversation,
  type GroupDescriptor,
} from "@eddi/app-kit/lib/api/groups";

// We need to mock the api module
vi.mock("@eddi/app-kit/lib/api-client", () => {
  const del = vi.fn();
  return {
    getErrorMessage: (error: unknown) => (error instanceof Error ? error.message : String(error)),
    api: {
      get: vi.fn(),
      post: vi.fn(),
      put: vi.fn(),
      delete: del,
      // Agents are deleted through this one, for a response header. Same stub, so a
      // test sees every delete in one list; a stub that answers Headers sets them.
      deleteWithResponse: vi.fn(async (path: string) => {
        const answer: unknown = await del(path);
        return { data: undefined, status: 200, headers: answer instanceof Headers ? answer : new Headers() };
      }),
      getAuthHeader: vi.fn().mockReturnValue({}),
      getBaseUrl: vi.fn().mockReturnValue("http://localhost:7070"),
    },
  };
});

describe("parseGroupResourceUri", () => {
  it("parses standard group URI", () => {
    const result = parseGroupResourceUri(
      "eddi://ai.labs.group/groupstore/groups/abc123?version=3"
    );
    expect(result.id).toBe("abc123");
    expect(result.version).toBe(3);
  });

  it("defaults version to 1 when missing", () => {
    const result = parseGroupResourceUri(
      "eddi://ai.labs.group/groupstore/groups/xyz"
    );
    expect(result.id).toBe("xyz");
    expect(result.version).toBe(1);
  });

  it("parses a plain path Location header", () => {
    const result = parseGroupResourceUri(
      "/groupstore/groups/grp42?version=2"
    );
    expect(result.id).toBe("grp42");
    expect(result.version).toBe(2);
  });

  it("parses an HTTP URL", () => {
    const result = parseGroupResourceUri(
      "http://localhost:7070/groupstore/groups/grp42?version=5"
    );
    expect(result.id).toBe("grp42");
    expect(result.version).toBe(5);
  });

  it("handles version=0 correctly", () => {
    const result = parseGroupResourceUri(
      "eddi://ai.labs.group/groupstore/groups/testgrp?version=0"
    );
    expect(result.id).toBe("testgrp");
    expect(result.version).toBe(0);
  });

  it("handles UUID resource IDs", () => {
    const result = parseGroupResourceUri(
      "eddi://ai.labs.group/groupstore/groups/550e8400-e29b-41d4-a716-446655440000?version=1"
    );
    expect(result.id).toBe("550e8400-e29b-41d4-a716-446655440000");
    expect(result.version).toBe(1);
  });

  it("handles corrupted backend data with version concatenated into path", () => {
    // Backend bug: syncDescriptor wrote "version" instead of "?version="
    const result = parseGroupResourceUri(
      "eddi://ai.labs.group/groupstore/groups/6a1f2a825e0172b6b7d9219fversion1"
    );
    expect(result.id).toBe("6a1f2a825e0172b6b7d9219f");
    expect(result.version).toBe(1);
  });

  it("handles corrupted backend data with higher version numbers", () => {
    const result = parseGroupResourceUri(
      "eddi://ai.labs.group/groupstore/groups/abc123version42"
    );
    expect(result.id).toBe("abc123");
    expect(result.version).toBe(42);
  });
});

describe("groupGroupsByName", () => {
  it("deduplicates by ID keeping highest version", () => {
    const descriptors: GroupDescriptor[] = [
      {
        resource: "eddi://ai.labs.group/groupstore/groups/g1?version=1",
        name: "Group A",
        description: "v1",
        createdOn: 1000,
        lastModifiedOn: 2000,
      },
      {
        resource: "eddi://ai.labs.group/groupstore/groups/g1?version=3",
        name: "Group A v3",
        description: "v3",
        createdOn: 1000,
        lastModifiedOn: 4000,
      },
      {
        resource: "eddi://ai.labs.group/groupstore/groups/g2?version=1",
        name: "Group B",
        description: "d B",
        createdOn: 500,
        lastModifiedOn: 3000,
      },
    ];

    const result = groupGroupsByName(descriptors);
    expect(result).toHaveLength(2);
    // g1 should have version 3
    const g1 = result.find((g) => g.id === "g1");
    expect(g1?.version).toBe(3);
    expect(g1?.name).toBe("Group A v3");
  });

  it("sorts by lastModifiedOn descending", () => {
    const descriptors: GroupDescriptor[] = [
      {
        resource: "eddi://ai.labs.group/groupstore/groups/old?version=1",
        name: "Old",
        description: "",
        createdOn: 100,
        lastModifiedOn: 100,
      },
      {
        resource: "eddi://ai.labs.group/groupstore/groups/new?version=1",
        name: "New",
        description: "",
        createdOn: 200,
        lastModifiedOn: 200,
      },
    ];

    const result = groupGroupsByName(descriptors);
    expect(result[0]!.id).toBe("new");
    expect(result[1]!.id).toBe("old");
  });

  it("returns empty array for empty input", () => {
    expect(groupGroupsByName([])).toEqual([]);
  });
});

describe("deleteGroupWithMembers", () => {
  it("resolves current version before deleting each member", async () => {
    const { api } = await import("@eddi/app-kit/lib/api-client");
    const { deleteGroupWithMembers } = await import("@eddi/app-kit/lib/api/groups");

    // Mock currentversion endpoint → returns 5 for all agents
    vi.mocked(api.get).mockResolvedValue(5);
    // Mock deleteAgent → succeeds
    vi.mocked(api.delete).mockResolvedValue(undefined);

    await deleteGroupWithMembers("grp1", 1, {
      name: "Test Group",
      description: "Test",
      members: [
        { agentId: "agent-a", memberType: "AGENT", displayName: "A", speakingOrder: null, role: null },
        { agentId: "agent-b", memberType: "AGENT", displayName: "B", speakingOrder: null, role: null },
      ],
      moderatorAgentId: "agent-mod",
      style: "ROUND_TABLE",
      maxRounds: 3,
      phases: null,
      protocol: null,
    });

    // Should have called currentversion for each unique agent (agent-a, agent-b, agent-mod)
    const getCalls = vi.mocked(api.get).mock.calls;
    const currentVersionCalls = getCalls.filter(([path]) =>
      (path as string).includes("/currentversion")
    );
    expect(currentVersionCalls.length).toBe(3);

    // Delete calls should use version 5, not version 1
    const deleteCalls = vi.mocked(api.delete).mock.calls;
    // Group agents + the group itself
    expect(deleteCalls.length).toBeGreaterThanOrEqual(3);
    // Agent delete calls should include version=5
    const agentDeleteCalls = deleteCalls.filter(([path]) =>
      (path as string).includes("agentstore/agents/")
    );
    for (const [path] of agentDeleteCalls) {
      expect(path).toContain("version=5");
    }
  });

  it("touches no member agent when the group delete is refused", async () => {
    // A page still on a superseded version gets a 409 for the group. That delete
    // used to run last, after every member had already been soft-deleted.
    const { api } = await import("@eddi/app-kit/lib/api-client");
    const { deleteGroupWithMembers } = await import("@eddi/app-kit/lib/api/groups");
    vi.mocked(api.get).mockReset().mockResolvedValue(5);
    vi.mocked(api.delete)
      .mockReset()
      .mockImplementation(async (path: string) => {
        if (path.includes("groupstore/groups/")) {
          throw Object.assign(new Error("Conflict"), { status: 409 });
        }
        return undefined;
      });

    await expect(
      deleteGroupWithMembers("grp1", 1, {
        name: "Test Group",
        description: "Test",
        members: [
          { agentId: "agent-a", memberType: "AGENT", displayName: "A", speakingOrder: null, role: null },
        ],
        moderatorAgentId: "agent-mod",
        style: "ROUND_TABLE",
        maxRounds: 3,
        phases: null,
        protocol: null,
      }),
    ).rejects.toThrow("Conflict");

    const agentDeletes = vi
      .mocked(api.delete)
      .mock.calls.filter(([path]) => (path as string).includes("agentstore/agents/"));
    expect(agentDeletes).toEqual([]);
  });
});

describe("deleteGroup — soft by default (review 2026-10-02 #7)", () => {
  it("sends permanent=false when the caller does not ask for a hard delete", async () => {
    const { api } = await import("@eddi/app-kit/lib/api-client");
    const { deleteGroup } = await import("@eddi/app-kit/lib/api/groups");
    vi.mocked(api.delete).mockClear();
    vi.mocked(api.delete).mockResolvedValue(undefined);

    await deleteGroup("grp1", 2);

    expect(vi.mocked(api.delete)).toHaveBeenCalledWith("/groupstore/groups/grp1?version=2&permanent=false");
  });

  it("sends permanent=true only when asked", async () => {
    const { api } = await import("@eddi/app-kit/lib/api-client");
    const { deleteGroup } = await import("@eddi/app-kit/lib/api/groups");
    vi.mocked(api.delete).mockClear();
    vi.mocked(api.delete).mockResolvedValue(undefined);

    await deleteGroup("grp1", 2, true);

    expect(vi.mocked(api.delete)).toHaveBeenCalledWith("/groupstore/groups/grp1?version=2&permanent=true");
  });
});

describe("parseIdFromLocation", () => {
  it("drops the version query — the Workforce duplicate built /{id}?version=1/settings from it", async () => {
    const { parseIdFromLocation } = await import("@eddi/app-kit/lib/api/location-version");
    expect(parseIdFromLocation("/groupstore/groups/abc123?version=1")).toBe("abc123");
    expect(parseIdFromLocation("eddi://ai.labs.group/groupstore/groups/abc123?version=7")).toBe("abc123");
    expect(parseIdFromLocation("http://h/groupstore/groups/abc123")).toBe("abc123");
    expect(parseIdFromLocation("")).toBeNull();
    expect(parseIdFromLocation(undefined)).toBeNull();
  });
});

describe("deleteGroupWithMembers — failures are reported, and a permanent delete keeps the group until its members are gone", () => {
  const config = {
    name: "G",
    description: "",
    members: [
      { agentId: "agent-a", memberType: "AGENT" as const, displayName: "A", speakingOrder: null, role: null },
      { agentId: "agent-b", memberType: "AGENT" as const, displayName: "B", speakingOrder: null, role: null },
    ],
    moderatorAgentId: null,
    style: "ROUND_TABLE" as const,
    maxRounds: 1,
    phases: null,
    protocol: null,
  };

  async function setup(opts: { groupCurrent?: number; failAgent?: { id: string; status: number } }) {
    const { api } = await import("@eddi/app-kit/lib/api-client");
    const groups = await import("@eddi/app-kit/lib/api/groups");
    vi.mocked(api.get).mockReset().mockImplementation(async (path: string) =>
      path.includes("groupstore/groups/") ? (opts.groupCurrent ?? 3) : 7,
    );
    vi.mocked(api.delete)
      .mockReset()
      .mockImplementation(async (path: string) => {
        if (opts.failAgent && path.includes(`agentstore/agents/${opts.failAgent.id}`)) {
          throw Object.assign(new Error("refused"), { status: opts.failAgent.status });
        }
        return undefined;
      });
    const calls = () => vi.mocked(api.delete).mock.calls.map(([path]) => path as string);
    return { groups, calls };
  }

  it("permanent: a member that cannot be deleted keeps the group (nothing purged) and is reported", async () => {
    const { groups, calls } = await setup({ failAgent: { id: "agent-b", status: 409 } });
    const err = await groups.deleteGroupWithMembers("grp1", 3, config as never, true).catch((e) => e);
    expect(err).toBeInstanceOf(groups.GroupMembersDeleteError);
    expect(err.failedAgentIds).toEqual(["agent-b"]);
    expect(err.groupDeleted).toBe(false);
    expect(calls().some((p) => p.includes("groupstore/groups/"))).toBe(false);
  });

  it("permanent: deletes the group last, permanently, once every member is gone (a 404 member counts as gone)", async () => {
    const { groups, calls } = await setup({ failAgent: { id: "agent-b", status: 404 } });
    await groups.deleteGroupWithMembers("grp1", 3, config as never, true);
    const all = calls();
    expect(all[all.length - 1]).toBe("/groupstore/groups/grp1?version=3&permanent=true");
    expect(all.filter((p) => p.includes("agentstore/agents/")).every((p) => p.includes("permanent=true"))).toBe(true);
  });

  it("permanent: a superseded group version is refused before anything is deleted", async () => {
    const { groups, calls } = await setup({ groupCurrent: 4 });
    await expect(groups.deleteGroupWithMembers("grp1", 3, config as never, true)).rejects.toThrow(/version 4/);
    expect(calls()).toEqual([]);
  });

  it("soft: a member that cannot be deleted is reported, not swallowed", async () => {
    const { groups, calls } = await setup({ failAgent: { id: "agent-a", status: 403 } });
    const err = await groups.deleteGroupWithMembers("grp1", 3, config as never).catch((e) => e);
    expect(err).toBeInstanceOf(groups.GroupMembersDeleteError);
    expect(err.groupDeleted).toBe(true);
    expect(err.failedAgentIds).toEqual(["agent-a"]);
    // A plain refusal is not an open-conversations one: nothing to ask about.
    expect(err.withOpenConversations).toEqual([]);
    expect(calls()[0]).toBe("/groupstore/groups/grp1?version=3&permanent=false");
  });
});

/**
 * A deployed member with active conversations is refused with 409
 * AGENT_HAS_OPEN_CONVERSATIONS (#1492). The delete never ends conversations by
 * itself: it reports those members apart, and only the resume — run after the
 * user confirmed — sends `endAllActiveConversations=true`, for those members only.
 */
describe("deleteGroupWithMembers — members with active conversations", () => {
  const config = {
    name: "G",
    description: "",
    members: [
      { agentId: "agent-a", memberType: "AGENT" as const, displayName: "Ana", speakingOrder: null, role: null },
      { agentId: "agent-b", memberType: "AGENT" as const, displayName: "Ben", speakingOrder: null, role: null },
      { agentId: "agent-c", memberType: "AGENT" as const, displayName: "Cy", speakingOrder: null, role: null },
    ],
    moderatorAgentId: null,
    style: "ROUND_TABLE" as const,
    maxRounds: 1,
    phases: null,
    protocol: null,
  };

  /** The body ResourceInUseGuard.requireNoOpenConversations sends, field for field. */
  function openConversations409(agentId: string, count: number) {
    return Object.assign(new Error("2 active conversation(s) are open on this deployed agent and it was not deleted."), {
      status: 409,
      body: {
        error: "2 active conversation(s) are open on this deployed agent and it was not deleted.",
        code: "AGENT_HAS_OPEN_CONVERSATIONS",
        resource: { type: "agent", id: agentId },
        openConversations: { "1": count },
        openConversationsCount: count,
        override: "endAllActiveConversations=true",
      },
    });
  }

  /** agent-b has open conversations (refused unless the flag is sent); agent-c optionally fails with 403. */
  async function setup(opts: { failC?: boolean } = {}) {
    const { api } = await import("@eddi/app-kit/lib/api-client");
    const groups = await import("@eddi/app-kit/lib/api/groups");
    vi.mocked(api.get).mockReset().mockImplementation(async (path: string) =>
      path.includes("groupstore/groups/") ? 3 : 7,
    );
    vi.mocked(api.delete)
      .mockReset()
      .mockImplementation(async (path: string) => {
        if (path.includes("agentstore/agents/agent-b") && !path.includes("endAllActiveConversations=true")) {
          throw openConversations409("agent-b", 2);
        }
        if (opts.failC && path.includes("agentstore/agents/agent-c")) {
          throw Object.assign(new Error("forbidden"), { status: 403 });
        }
        return undefined;
      });
    const calls = () => vi.mocked(api.delete).mock.calls.map(([path]) => path as string);
    return { groups, calls };
  }

  it("soft: reports the member apart, with its count and name, and sends no flag", async () => {
    const { groups, calls } = await setup();
    const err = await groups.deleteGroupWithMembers("grp1", 3, config as never).catch((e) => e);
    expect(err).toBeInstanceOf(groups.GroupMembersDeleteError);
    expect(err.groupDeleted).toBe(true);
    expect(err.failedAgentIds).toEqual(["agent-b"]);
    expect(err.withOpenConversations).toEqual([{ agentId: "agent-b", openConversations: 2 }]);
    expect(err.memberNames["agent-b"]).toBe("Ben");
    expect(calls().some((p) => p.includes("endAllActiveConversations"))).toBe(false);
  });

  it("reports a member deleted with conversations left open, also when another member failed", async () => {
    const { api } = await import("@eddi/app-kit/lib/api-client");
    const groups = await import("@eddi/app-kit/lib/api/groups");
    let failC = false;
    vi.mocked(api.get).mockReset().mockImplementation(async () => 3);
    vi.mocked(api.delete)
      .mockReset()
      .mockImplementation(async (path: string) => {
        if (path.includes("agentstore/agents/agent-b")) return new Headers({ "X-Conversations-Left-Open": "true" });
        if (failC && path.includes("agentstore/agents/agent-c")) throw new Error("down");
        return undefined;
      });
    expect(await groups.deleteGroupWithMembers("grp1", 3, config as never)).toEqual(["agent-b"]);

    failC = true;
    const err = await groups.deleteGroupWithMembers("grp1", 3, config as never).catch((e) => e);
    expect(err.failedAgentIds).toEqual(["agent-c"]);
    expect(err.conversationsLeftOpen).toEqual(["agent-b"]);
  });

  it("keeps the left-open members when the final group delete fails", async () => {
    const { api } = await import("@eddi/app-kit/lib/api-client");
    const groups = await import("@eddi/app-kit/lib/api/groups");
    const { describeGroupDeleteError } = await import("@eddi/app-kit/lib/group-delete-errors");
    vi.mocked(api.get).mockReset().mockImplementation(async () => 3);
    const refused = Object.assign(new Error("the group changed"), { status: 409 });
    vi.mocked(api.delete)
      .mockReset()
      .mockImplementation(async (path: string) => {
        if (path.includes("agentstore/agents/agent-b")) return new Headers({ "X-Conversations-Left-Open": "true" });
        if (path.includes("groupstore/groups/")) throw refused;
        return undefined;
      });

    const err = await groups.deleteGroupWithMembers("grp1", 3, config as never, true).catch((e) => e);

    expect(err).toBeInstanceOf(groups.GroupDeleteAfterMembersError);
    expect(err.conversationsLeftOpen).toEqual(["agent-b"]);
    expect(err.cause).toBe(refused);
    expect(err.status).toBe(409);
    const t = ((key: string, _fallback: string, vars?: { names?: string }) => `${key} ${vars?.names ?? ""}`) as never;
    const said = describeGroupDeleteError(err, t);
    expect(said).toContain("the group changed");
    expect(said).toContain("groups.deleteMembersConversationsLeftOpen Ben (agent-b)");
  });

  it("a 409 without that code (a stale version) is an ordinary failure", async () => {
    const { api } = await import("@eddi/app-kit/lib/api-client");
    const groups = await import("@eddi/app-kit/lib/api/groups");
    vi.mocked(api.get).mockReset().mockImplementation(async () => 3);
    vi.mocked(api.delete)
      .mockReset()
      .mockImplementation(async (path: string) => {
        if (path.includes("agentstore/agents/agent-a")) {
          throw Object.assign(new Error("stale"), { status: 409, body: { error: "stale version" } });
        }
        return undefined;
      });
    const err = await groups.deleteGroupWithMembers("grp1", 3, config as never).catch((e) => e);
    expect(err.failedAgentIds).toEqual(["agent-a"]);
    expect(err.withOpenConversations).toEqual([]);
  });

  it("soft resume: retries only the members still there, flag only for the confirmed one, never the group again", async () => {
    const { groups, calls } = await setup({ failC: true });
    const first = await groups.deleteGroupWithMembers("grp1", 3, config as never).catch((e) => e);
    expect(first.failedAgentIds).toEqual(["agent-b", "agent-c"]);
    const before = calls().length;

    const second = await groups
      .resumeGroupDeleteEndingConversations("grp1", 3, config as never, first)
      .catch((e) => e);

    const retried = calls().slice(before);
    expect(retried).toHaveLength(2);
    expect(retried.find((p) => p.includes("agent-b"))).toContain("endAllActiveConversations=true");
    expect(retried.find((p) => p.includes("agent-c"))).not.toContain("endAllActiveConversations");
    expect(retried.some((p) => p.includes("groupstore/groups/"))).toBe(false);
    // agent-c's own failure is still reported; agent-b is gone.
    expect(second).toBeInstanceOf(groups.GroupMembersDeleteError);
    expect(second.failedAgentIds).toEqual(["agent-c"]);
    expect(second.withOpenConversations).toEqual([]);
  });

  it("permanent: keeps the group, and the resume purges it last once the confirmed member is gone", async () => {
    const { groups, calls } = await setup();
    const first = await groups.deleteGroupWithMembers("grp1", 3, config as never, true).catch((e) => e);
    expect(first.groupDeleted).toBe(false);
    expect(calls().some((p) => p.includes("groupstore/groups/"))).toBe(false);
    const before = calls().length;

    await groups.resumeGroupDeleteEndingConversations("grp1", 3, config as never, first);

    const retried = calls().slice(before);
    const flagged = retried.filter((p) => p.includes("endAllActiveConversations=true"));
    expect(flagged).toEqual([expect.stringContaining("agentstore/agents/agent-b")]);
    expect(retried[retried.length - 1]).toBe("/groupstore/groups/grp1?version=3&permanent=true");
  });
});

describe("isHumanInputAcknowledgement", () => {
  it("recognises the pending member's acknowledgement", () => {
    expect(
      isHumanInputAcknowledgement({ groupConversationId: "gc-1", accepted: true, state: "IN_PROGRESS" }),
    ).toBe(true);
  });

  it("does not mistake the full conversation for one", () => {
    const conversation = { id: "gc-1", transcript: [], state: "IN_PROGRESS" } as unknown as GroupConversation;
    expect(isHumanInputAcknowledgement(conversation)).toBe(false);
  });
});
