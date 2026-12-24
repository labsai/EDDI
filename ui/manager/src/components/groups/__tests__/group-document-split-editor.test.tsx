import { describe, it, expect, vi, beforeEach } from "vitest";
import { fireEvent, screen, within } from "@testing-library/react";
import { renderWithProviders } from "@eddi/app-kit/test/test-utils";

const mockMutate = vi.fn();
vi.mock("@eddi/app-kit/hooks/use-groups", () => ({
  useUpdateGroup: () => ({ mutate: mockMutate, isPending: false }),
}));

vi.mock("@eddi/app-kit/hooks/use-agents", () => ({
  useAgentDescriptors: () => ({ data: [] }),
  groupAgentsByName: () => [],
}));

import { GroupAdvancedEditor } from "@eddi/app-kit/components/groups/group-advanced-editor";
import type { AgentGroupConfiguration, GroupMember } from "@eddi/app-kit/lib/api/groups";
import { chapterTakers } from "@eddi/app-kit/lib/group-document-split";

/**
 * The document-split panel (WP-3.5) and the member-sharing switch (WP-3.4) in
 * the group's collaboration editor: minimal JSON, untouched blocks saved
 * byte-identical, switch off removes the block, and only live keys render.
 */

const member = (agentId: string, role: string, memberType: GroupMember["memberType"] = "AGENT") =>
  ({ agentId, displayName: agentId, speakingOrder: 1, role, memberType }) as GroupMember;

const MEMBERS: GroupMember[] = [
  member("mod", "Lead"),
  member("a", "Reviewer"),
  member("b", "Reviewer"),
  member("c", "Writer"),
  member("human-1", "Reviewer", "HUMAN"),
];

function makeConfig(overrides: Partial<AgentGroupConfiguration> = {}): AgentGroupConfiguration {
  return {
    name: "Readers",
    description: "",
    style: "TASK_FORCE",
    maxRounds: 1,
    members: MEMBERS,
    moderatorAgentId: "mod",
    phases: null,
    protocol: null,
    ...overrides,
  } as AgentGroupConfiguration;
}

const savedConfig = () => mockMutate.mock.calls[0]![0].config as AgentGroupConfiguration;

function render(config = makeConfig()) {
  renderWithProviders(<GroupAdvancedEditor config={config} groupId="g1" groupVersion={1} onDone={vi.fn()} />);
}

const save = () => fireEvent.click(screen.getByTestId("adv-save"));

describe("GroupDocumentSplitSection", () => {
  beforeEach(() => mockMutate.mockReset());

  it("saves an untouched group with both blocks byte-identical", () => {
    const config = makeConfig({
      documentSplit: {
        enabled: true,
        split: { strategy: "OUTLINE", maxUnits: 30 },
        perUnitInstruction: "Summarize {unit.title}",
        assign: "ROLE:Reviewer",
        waitForStructure: false,
        retryOnOtherMember: false,
        merge: { strategy: "CONCATENATE" },
        maxCostPerUnit: 0.25,
      },
      attachmentConfig: { allowMemberSharing: true, maxSharedPerDiscussion: 5 },
    });
    render(config);
    save();
    expect(JSON.stringify(savedConfig())).toBe(JSON.stringify(config));
  });

  it("keeps explicit null blocks as null when untouched", () => {
    const config = makeConfig({ documentSplit: null, attachmentConfig: null });
    render(config);
    save();
    expect(JSON.stringify(savedConfig())).toBe(JSON.stringify(config));
  });

  it("offers only live values when nothing unavailable is stored", () => {
    render();
    fireEvent.click(screen.getByTestId("split-enable"));
    const options = (id: string) => [...(screen.getByTestId(id) as HTMLSelectElement).options].map((o) => o.value);
    expect(options("split-assign")).toEqual(["", "ROUND_ROBIN", "ROLE"]);
    expect(options("split-merge")).toEqual(["", "MODERATOR_SYNTHESIS", "CONCATENATE"]);
    expect(options("split-failure")).toEqual(["", "NOTE_GAP", "FAIL"]);
  });

  it("writes no block for a group that has none", () => {
    render();
    save();
    const saved = savedConfig();
    expect("documentSplit" in saved).toBe(false);
    expect("attachmentConfig" in saved).toBe(false);
  });

  it("writes only `enabled` when switched on", () => {
    render();
    fireEvent.click(screen.getByTestId("split-enable"));
    save();
    expect(JSON.stringify(savedConfig().documentSplit)).toBe(JSON.stringify({ enabled: true }));
  });

  it("writes the touched fields only, and clearing one removes it", () => {
    render();
    fireEvent.click(screen.getByTestId("split-enable"));
    fireEvent.change(screen.getByTestId("split-maxUnitsPerMember"), { target: { value: "3" } });
    fireEvent.change(screen.getByTestId("split-maxCostPerUnit"), { target: { value: "0.25" } });
    fireEvent.change(screen.getByTestId("split-merge"), { target: { value: "CONCATENATE" } });
    fireEvent.change(screen.getByTestId("split-failure"), { target: { value: "FAIL" } });
    fireEvent.change(screen.getByTestId("split-failure"), { target: { value: "" } });
    save();
    expect(savedConfig().documentSplit).toEqual({
      enabled: true,
      maxUnitsPerMember: 3,
      maxCostPerUnit: 0.25,
      merge: { strategy: "CONCATENATE" },
    });
  });

  it("drops an emptied merge object instead of saving {}", () => {
    render(makeConfig({ documentSplit: { enabled: true, merge: { strategy: "CONCATENATE" } } }));
    fireEvent.change(screen.getByTestId("split-merge"), { target: { value: "" } });
    save();
    expect(JSON.stringify(savedConfig().documentSplit)).toBe(JSON.stringify({ enabled: true }));
  });

  it("writes the retry switch only when it is off, because the backend default is on", () => {
    render(makeConfig({ documentSplit: { enabled: true } }));
    const retry = screen.getByTestId("split-retryOnOtherMember");
    expect(retry).toBeChecked();
    fireEvent.click(retry);
    save();
    expect(savedConfig().documentSplit).toEqual({ enabled: true, retryOnOtherMember: false });
  });

  it("switching the retry back on removes the key", () => {
    render(makeConfig({ documentSplit: { enabled: true, retryOnOtherMember: false } }));
    fireEvent.click(screen.getByTestId("split-retryOnOtherMember"));
    save();
    expect(savedConfig().documentSplit).toEqual({ enabled: true });
  });

  it("keeps the keys it does not render when another field is edited", () => {
    render(
      makeConfig({
        documentSplit: { enabled: true, split: { strategy: "PAGES", pagesPerUnit: 5 }, waitForStructure: false, retryOnOtherMember: false },
      }),
    );
    fireEvent.change(screen.getByTestId("split-maxParallelUnits"), { target: { value: "2" } });
    save();
    expect(savedConfig().documentSplit).toEqual({
      enabled: true,
      split: { strategy: "PAGES", pagesPerUnit: 5 },
      waitForStructure: false,
      retryOnOtherMember: false,
      maxParallelUnits: 2,
    });
  });

  it("removes an enabled block when switched off", () => {
    render(makeConfig({ documentSplit: { enabled: true, maxUnitsPerMember: 3 } }));
    fireEvent.click(screen.getByTestId("split-enable"));
    save();
    expect("documentSplit" in savedConfig()).toBe(false);
  });

  it("keeps a custom split, with enabled false, when an enabled block is switched off", () => {
    // Configured tasks' file parts resolve under the block's split, so removing it
    // would renumber the units they name.
    render(makeConfig({ documentSplit: { enabled: true, split: { strategy: "PAGES", pagesPerUnit: 5 }, maxUnitsPerMember: 3 } }));
    fireEvent.click(screen.getByTestId("split-enable"));
    save();
    expect(savedConfig().documentSplit).toEqual({
      enabled: false,
      split: { strategy: "PAGES", pagesPerUnit: 5 },
      maxUnitsPerMember: 3,
    });
  });

  it("brings every key back when switched off and on again", () => {
    const config = makeConfig({
      documentSplit: { enabled: true, split: { strategy: "PAGES" }, waitForStructure: false, maxUnitsPerMember: 3 },
    });
    render(config);
    fireEvent.click(screen.getByTestId("split-enable"));
    fireEvent.click(screen.getByTestId("split-enable"));
    save();
    expect(JSON.stringify(savedConfig())).toBe(JSON.stringify(config));
  });

  it("restores a stored block that was not enabled when switched on and off again", () => {
    const stored = { enabled: false, split: { strategy: "OUTLINE" } };
    render(makeConfig({ documentSplit: stored }));
    fireEvent.click(screen.getByTestId("split-enable"));
    fireEvent.change(screen.getByTestId("split-maxUnitsPerMember"), { target: { value: "3" } });
    fireEvent.click(screen.getByTestId("split-enable"));
    save();
    // The stored split still decides how configured tasks' file parts resolve.
    expect(savedConfig().documentSplit).toBe(stored);
  });

  it("brings edits back when a block stored as off is switched on, edited, off and on again", () => {
    render(makeConfig({ documentSplit: { enabled: false, split: { strategy: "OUTLINE" } } }));
    fireEvent.click(screen.getByTestId("split-enable"));
    fireEvent.change(screen.getByTestId("split-maxUnitsPerMember"), { target: { value: "3" } });
    fireEvent.click(screen.getByTestId("split-enable"));
    fireEvent.click(screen.getByTestId("split-enable"));
    save();
    expect(savedConfig().documentSplit).toEqual({ enabled: true, split: { strategy: "OUTLINE" }, maxUnitsPerMember: 3 });
  });

  it("offers no BID and no HIERARCHICAL, but keeps a stored one", () => {
    render(makeConfig({ documentSplit: { enabled: true, assign: "BID", merge: { strategy: "HIERARCHICAL" } } }));
    const assign = screen.getByTestId("split-assign") as HTMLSelectElement;
    const merge = screen.getByTestId("split-merge") as HTMLSelectElement;
    expect([...assign.options].map((o) => o.value)).toEqual(["", "ROUND_ROBIN", "ROLE", "BID"]);
    expect([...merge.options].map((o) => o.value)).toEqual(["", "MODERATOR_SYNTHESIS", "CONCATENATE", "HIERARCHICAL"]);
    expect(assign.value).toBe("BID");
    expect(within(assign).getByTestId("split-stored-option")).toHaveTextContent(/stored; not offered/);
    save();
    expect(savedConfig().documentSplit).toEqual({ enabled: true, assign: "BID", merge: { strategy: "HIERARCHICAL" } });
  });

  it("assigns by role with the members' roles", () => {
    render();
    fireEvent.click(screen.getByTestId("split-enable"));
    fireEvent.change(screen.getByTestId("split-assign"), { target: { value: "ROLE" } });
    // Roles of non-HUMAN members, in member order.
    const role = screen.getByTestId("split-role") as HTMLSelectElement;
    expect([...role.options].map((o) => o.value)).toEqual(["Lead", "Reviewer", "Writer"]);
    fireEvent.change(role, { target: { value: "Reviewer" } });
    save();
    expect(savedConfig().documentSplit?.assign).toBe("ROLE:Reviewer");
  });

  it("keeps a stored role no member has any more", () => {
    render(makeConfig({ documentSplit: { enabled: true, assign: "ROLE:Gone" } }));
    expect((screen.getByTestId("split-role") as HTMLSelectElement).value).toBe("Gone");
    expect(screen.getByTestId("split-error-members")).toBeInTheDocument();
    expect(screen.getByTestId("adv-save")).toBeDisabled();
  });

  it("offers a stored role in its own casing and keeps it selected", () => {
    render(makeConfig({ documentSplit: { enabled: true, assign: "ROLE:reviewer" } }));
    const role = screen.getByTestId("split-role") as HTMLSelectElement;
    expect([...role.options].map((o) => o.value)).toEqual(["Lead", "Reviewer", "Writer", "reviewer"]);
    expect(role.value).toBe("reviewer");
    expect(screen.queryByTestId("split-error-members")).not.toBeInTheDocument();
  });

  it("compares roles as the backend's equalsIgnoreCase does", () => {
    const takers = (role: string, assigned: string) =>
      chapterTakers({ members: [member("a", role)], moderatorAgentId: "" }, `ROLE:${assigned}`);
    expect(takers("\u0130", "i")).toBe(1); // Turkish dotted capital I
    expect(takers("\u03a3", "\u03c2")).toBe(1); // Greek final sigma
    expect(takers("\u00df", "SS")).toBe(0);
  });

  it("counts a padded member role, which the save trims", () => {
    const config = { members: [member("a", " Reviewer ")], moderatorAgentId: "" };
    expect(chapterTakers(config, "ROLE:Reviewer")).toBe(1);
  });

  it("does not hold back sharing switched off for a split the server accepts", () => {
    const config = makeConfig({
      members: [...MEMBERS, member("d", "\u0130")],
      documentSplit: { enabled: true, assign: "ROLE:i" },
      attachmentConfig: { allowMemberSharing: true },
    });
    render(config);
    fireEvent.click(screen.getByTestId("sharing-enable"));
    save();
    expect("attachmentConfig" in savedConfig()).toBe(false);
    expect(savedConfig().documentSplit).toBe(config.documentSplit);
  });

  it("states the capacity rule with the members the backend hands chapters to", () => {
    render(makeConfig({ documentSplit: { enabled: true, maxUnitsPerMember: 5 } }));
    // Round robin: not the moderator, not the HUMAN member → a, b, c.
    expect(screen.getByTestId("split-capacity")).toHaveTextContent("3 member(s) × 5 chapters = at most 15 tasks");
  });

  it("counts takers like DocumentSplitSource.takers", () => {
    expect(chapterTakers(makeConfig(), undefined)).toBe(3);
    expect(chapterTakers(makeConfig(), "ROLE:reviewer")).toBe(2);
    // The moderator takes chapters only when no one else is left.
    expect(chapterTakers(makeConfig({ members: [member("mod", "Lead"), member("h", "X", "HUMAN")] }), "ROUND_ROBIN")).toBe(1);
    expect(chapterTakers(makeConfig({ members: [member("h", "X", "HUMAN")] }), undefined)).toBe(0);
  });

  it("inserts a placeholder chip and refuses any other expression", () => {
    render();
    fireEvent.click(screen.getByTestId("split-enable"));
    fireEvent.change(screen.getByTestId("split-instruction"), { target: { value: "Read " } });
    fireEvent.click(screen.getByTestId("split-chip-{unit.title}"));
    expect((screen.getByTestId("split-instruction") as HTMLTextAreaElement).value).toContain("{unit.title}");
    expect(screen.getByTestId("adv-save")).not.toBeDisabled();

    fireEvent.change(screen.getByTestId("split-instruction"), { target: { value: "Read {inject:secret}" } });
    expect(screen.getByTestId("split-error-perUnitInstruction")).toBeInTheDocument();
    expect(screen.getByTestId("adv-save")).toBeDisabled();
  });

  it("blocks a cost ceiling of 0 and a member count above the ceiling", () => {
    render();
    fireEvent.click(screen.getByTestId("split-enable"));
    fireEvent.change(screen.getByTestId("split-maxCostPerUnit"), { target: { value: "0" } });
    expect(screen.getByTestId("split-error-maxCostPerUnit")).toBeInTheDocument();
    expect(screen.getByTestId("adv-save")).toBeDisabled();
    fireEvent.change(screen.getByTestId("split-maxCostPerUnit"), { target: { value: "" } });
    fireEvent.change(screen.getByTestId("split-maxUnitsPerMember"), { target: { value: "51" } });
    expect(screen.getByTestId("split-error-maxUnitsPerMember")).toBeInTheDocument();
    expect(screen.getByTestId("adv-save")).toBeDisabled();
  });

  it("does not show the panel in a style without PLAN/EXECUTE unless a block is stored", () => {
    render(makeConfig({ style: "ROUND_TABLE" }));
    expect(screen.queryByTestId("group-document-split")).not.toBeInTheDocument();
  });
});

describe("GroupMemberSharingSection", () => {
  beforeEach(() => mockMutate.mockReset());

  it("writes only allowMemberSharing when switched on, then the cap once typed", () => {
    render(makeConfig({ style: "ROUND_TABLE" }));
    fireEvent.click(screen.getByTestId("sharing-enable"));
    save();
    expect(JSON.stringify(savedConfig().attachmentConfig)).toBe(JSON.stringify({ allowMemberSharing: true }));
  });

  it("saves the cap and removes the block when switched off", () => {
    render();
    fireEvent.click(screen.getByTestId("sharing-enable"));
    fireEvent.change(screen.getByTestId("sharing-max"), { target: { value: "7" } });
    save();
    expect(savedConfig().attachmentConfig).toEqual({ allowMemberSharing: true, maxSharedPerDiscussion: 7 });

    mockMutate.mockReset();
    fireEvent.click(screen.getByTestId("sharing-enable"));
    save();
    expect("attachmentConfig" in savedConfig()).toBe(false);
  });

  it("brings the cap back when switched off and on again", () => {
    const config = makeConfig({ attachmentConfig: { allowMemberSharing: true, maxSharedPerDiscussion: 3 } });
    render(config);
    fireEvent.click(screen.getByTestId("sharing-enable"));
    fireEvent.click(screen.getByTestId("sharing-enable"));
    save();
    expect(JSON.stringify(savedConfig())).toBe(JSON.stringify(config));
  });

  it("restores a stored block that was off", () => {
    const stored = { allowMemberSharing: false, maxSharedPerDiscussion: 3 };
    render(makeConfig({ attachmentConfig: stored }));
    fireEvent.click(screen.getByTestId("sharing-enable"));
    fireEvent.click(screen.getByTestId("sharing-enable"));
    save();
    expect(savedConfig().attachmentConfig).toBe(stored);
  });

  it("brings the typed cap back when a block stored as off is switched on, off and on again", () => {
    render(makeConfig({ attachmentConfig: { allowMemberSharing: false } }));
    fireEvent.click(screen.getByTestId("sharing-enable"));
    fireEvent.change(screen.getByTestId("sharing-max"), { target: { value: "7" } });
    fireEvent.click(screen.getByTestId("sharing-enable"));
    fireEvent.click(screen.getByTestId("sharing-enable"));
    save();
    expect(savedConfig().attachmentConfig).toEqual({ allowMemberSharing: true, maxSharedPerDiscussion: 7 });
  });

  it("blocks a cap of 0", () => {
    render();
    fireEvent.click(screen.getByTestId("sharing-enable"));
    fireEvent.change(screen.getByTestId("sharing-max"), { target: { value: "0" } });
    expect(screen.getByTestId("sharing-error")).toBeInTheDocument();
    expect(screen.getByTestId("adv-save")).toBeDisabled();
  });
});
