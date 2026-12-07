import { afterEach, describe, expect, it, vi } from "vitest";
import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { http, HttpResponse } from "msw";
import { toast } from "sonner";
import { renderPage } from "@eddi/app-kit/test/test-utils";
import { server } from "@eddi/app-kit/test/mocks/server";
import { GroupDetailPage } from "@/pages/group-detail";

/**
 * The cancel endpoint answers 202 while a running discussion is only stopping,
 * and 200 with the state it is in otherwise. The sidebar's cancel must say
 * which — "cancelled" for a discussion that is still stopping, or that finished
 * before the cancel landed, would be false.
 */

const doc = (state: string) => ({
  id: "gc-1",
  groupId: "grp1",
  userId: "admin",
  state,
  originalQuestion: "Ship it?",
  transcript: [],
  memberConversationIds: {},
  currentPhaseIndex: 0,
  currentPhaseName: "Initial Opinions",
  synthesizedAnswer: null,
  depth: 0,
  taskList: null,
  dynamicMembers: [],
  createdAgentIds: [],
  retainedAgentIds: [],
  availableActions: [],
  created: "2026-11-20T10:00:00Z",
  lastModified: "2026-11-20T10:00:00Z",
});

async function cancelFromSidebar() {
  const item = await screen.findByTestId("discussion-item-gc-1");
  const row = item.parentElement ?? item;
  await userEvent.click(within(row).getByRole("button", { name: "Cancel discussion" }));
  const dialog = await screen.findByRole("dialog");
  await userEvent.click(within(dialog).getByRole("button", { name: "Cancel discussion" }));
}

describe("GroupDetailPage — cancel answers", () => {
  afterEach(() => vi.restoreAllMocks());

  it.each([
    { status: 202, state: "IN_PROGRESS", kind: "info", text: "Stopping the discussion — it ends before its next turn" },
    { status: 200, state: "CANCELLED", kind: "success", text: "Discussion cancelled" },
    { status: 200, state: "COMPLETED", kind: "info", text: "The discussion had already finished" },
  ] as const)("answered $status with $state says: $text", async ({ status, state, kind, text }) => {
    const info = vi.spyOn(toast, "info");
    const success = vi.spyOn(toast, "success");
    server.use(
      http.get("*/groups/:groupId/conversations", () => HttpResponse.json([doc("AWAITING_HUMAN_INPUT")])),
      http.get("*/groups/:groupId/conversations/:gcId", () => HttpResponse.json(doc("AWAITING_HUMAN_INPUT"))),
      http.post("*/groups/:groupId/conversations/:gcId/cancel", () => HttpResponse.json(doc(state), { status })),
    );
    renderPage("/manage/groups/grp1?version=1", <GroupDetailPage />, "/manage/groups/:id");

    await cancelFromSidebar();

    const spy = kind === "info" ? info : success;
    await waitFor(() => expect(spy).toHaveBeenCalledWith(text));
    // Never both: a stopping or finished discussion is not reported as cancelled.
    if (kind === "info") expect(success).not.toHaveBeenCalledWith("Discussion cancelled");
  });
});
