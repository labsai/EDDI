import { describe, it, expect, vi, beforeEach } from "vitest";
import { fireEvent, screen } from "@testing-library/react";
import { renderWithProviders, userEvent } from "@eddi/app-kit/test/test-utils";

const mockMutate = vi.fn();
vi.mock("@eddi/app-kit/hooks/use-groups", () => ({
  useUpdateGroup: () => ({ mutate: mockMutate, isPending: false }),
}));

import { GroupHitlEditor } from "@eddi/app-kit/components/groups/group-hitl-editor";
import { GroupHitlReviewFields } from "@eddi/app-kit/components/groups/group-hitl-review-fields";
import { groupReviewHasErrors, savedGroupReview } from "@eddi/app-kit/lib/hitl-group-review";
import type { AgentGroupConfiguration, DiscussionPhase } from "@eddi/app-kit/lib/api/groups";
import type { GroupHitlReviewConfig } from "@eddi/app-kit/lib/api/hitl";

function phase(name: string, requiresApproval: boolean): DiscussionPhase {
  return {
    name,
    type: "OPINION",
    participants: "ALL",
    turnOrder: "SEQUENTIAL",
    contextScope: "NONE",
    targetEachPeer: false,
    inputTemplate: null,
    repeats: 1,
    requiresApproval,
  };
}

function renderEditor(review?: GroupHitlReviewConfig) {
  const config = {
    name: "G",
    style: "ROUND_TABLE",
    maxRounds: 1,
    members: [],
    phases: [phase("Opinions", false), phase("Synthesis", true)],
    hitlConfig: { timeoutPolicy: "WAIT_INDEFINITELY", granularity: "PHASE", review },
  } as unknown as AgentGroupConfiguration;
  renderWithProviders(<GroupHitlEditor config={config} groupId="g1" groupVersion={1} onDone={vi.fn()} />);
}

const savedReview = () => mockMutate.mock.calls[0]![0].config.hitlConfig.review;

describe("GroupHitlEditor: editing and reporting", () => {
  beforeEach(() => mockMutate.mockReset());

  it("is folded by default and writes no review block when untouched", async () => {
    renderEditor();
    expect(screen.queryByTestId("group-hitl-allow-edits")).not.toBeInTheDocument();
    await userEvent.setup().click(screen.getByTestId("group-hitl-save"));
    expect(savedReview()).toBeUndefined();
  });

  it("offers a category for the gated phases only, and saves it", async () => {
    const user = userEvent.setup();
    renderEditor();
    await user.click(screen.getByTestId("group-hitl-review-toggle"));
    expect(screen.queryByTestId("group-hitl-category-Opinions")).not.toBeInTheDocument();
    fireEvent.change(screen.getByTestId("group-hitl-category-Synthesis"), { target: { value: "directory.submission" } });
    await user.click(screen.getByTestId("group-hitl-allow-edits"));
    await user.click(screen.getByTestId("group-hitl-save"));
    expect(savedReview()).toEqual({ allowResultEdits: true, phaseCategories: { Synthesis: "directory.submission" } });
  });

  it("blocks save on a category the server refuses", () => {
    renderEditor({ phaseCategories: { Synthesis: "Directory Submission" } });
    expect(screen.getByTestId("group-hitl-category-Synthesis")).toHaveAccessibleDescription(/lower-case letters/);
    expect(screen.getByTestId("group-hitl-save")).toBeDisabled();
  });

  it("keeps the reason codes it does not show", async () => {
    const reasonCodes = { TONE: "Wrong tone" };
    renderEditor({ reasonCodes, phaseCategories: { Synthesis: "a.b" } });
    fireEvent.change(screen.getByTestId("group-hitl-category-Synthesis"), { target: { value: "" } });
    await userEvent.setup().click(screen.getByTestId("group-hitl-save"));
    expect(savedReview()).toEqual({ reasonCodes });
  });

  it("shows a stored category of a phase that is no longer gated", () => {
    renderEditor({ phaseCategories: { Opinions: "old.name" } });
    expect(screen.getByTestId("group-hitl-category-Opinions")).toHaveValue("old.name");
  });

  it("shows no error for a phase named like an Object member that has no category", async () => {
    renderWithProviders(<GroupHitlReviewFields value={{}} phases={["constructor", "toString"]} onChange={vi.fn()} />);
    await userEvent.setup().click(screen.getByTestId("group-hitl-review-toggle"));
    expect(screen.getByTestId("group-hitl-category-constructor")).toHaveValue("");
    expect(screen.getByTestId("group-hitl-category-constructor")).not.toHaveAttribute("aria-invalid", "true");
    expect(screen.getByTestId("group-hitl-category-toString")).not.toHaveAttribute("aria-invalid", "true");
  });

  it("mirrors the server's limits", () => {
    expect(groupReviewHasErrors({ maxEditChars: 65_536 })).toBe(false);
    expect(groupReviewHasErrors({ maxEditChars: 65_537 })).toBe(true);
    expect(groupReviewHasErrors({ maxEditChars: 0 })).toBe(true);
    expect(groupReviewHasErrors({ phaseCategories: { a: "github.reply/x:1-2_3" } })).toBe(false);
    expect(groupReviewHasErrors({ phaseCategories: { a: "x".repeat(129) } })).toBe(true);
    expect(savedGroupReview({ allowResultEdits: undefined, phaseCategories: {} })).toBeUndefined();
  });
});
