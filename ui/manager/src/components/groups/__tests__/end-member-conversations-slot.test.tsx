import { afterEach, describe, expect, it, vi } from "vitest";
import { act, render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { EndMemberConversationsPromptSlot } from "@eddi/app-kit/components/groups/end-member-conversations-slot";
import {
  useEndMemberConversationsStore,
  type PendingEndMemberConversations,
} from "@eddi/app-kit/hooks/use-end-member-conversations";

// A tab open across a deployment: the dialog's chunk is gone.
vi.mock("@eddi/app-kit/components/groups/end-member-conversations-prompt", () => {
  throw new Error("Failed to fetch dynamically imported module");
});

const pending = {
  groupId: "g1",
  version: 1,
  config: { name: "Team", members: [] },
  error: { name: "GroupMembersDeleteError", failedAgentIds: ["a1"], withOpenConversations: [] },
  onDeleted: vi.fn(),
} as unknown as PendingEndMemberConversations;

afterEach(() => {
  act(() => useEndMemberConversationsStore.getState().setPending(null));
});

/**
 * The slot is mounted beside the app in AppProviders, outside both apps'
 * error boundaries: a dialog chunk that fails to load must stay inside it.
 */
describe("EndMemberConversationsPromptSlot — the dialog cannot be loaded", () => {
  it("shows what happened and how to go on instead of breaking the app; Dismiss drops the question", async () => {
    vi.spyOn(console, "error").mockImplementation(() => {});
    render(
      <>
        <p data-testid="the-app">app</p>
        <EndMemberConversationsPromptSlot />
      </>,
    );
    act(() => useEndMemberConversationsStore.getState().setPending(pending));

    expect(await screen.findByTestId("end-member-conversations-unavailable")).toBeInTheDocument();
    expect(screen.getByTestId("end-member-conversations-reload")).toBeInTheDocument();
    expect(screen.getByTestId("the-app")).toBeInTheDocument();

    await userEvent.click(screen.getByTestId("end-member-conversations-dismiss"));
    await waitFor(() => expect(screen.queryByTestId("end-member-conversations-unavailable")).toBeNull());
    expect(useEndMemberConversationsStore.getState().pending).toBeNull();
    expect(pending.onDeleted).not.toHaveBeenCalled();
  });
});
