import { describe, expect, it, vi } from "vitest";
import { screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { http, HttpResponse } from "msw";
import { server } from "@eddi/app-kit/test/mocks/server";
import { renderWithProviders } from "@eddi/app-kit/test/test-utils";
import { ApprovalsPage } from "@/pages/approvals";

vi.mock("sonner", () => ({ toast: { success: vi.fn(), error: vi.fn(), info: vi.fn(), warning: vi.fn() } }));

/**
 * The inbox cached a group's full review by conversation, so a discussion that
 * paused a second time showed the first pause's phase while the verdict was
 * bound to the second pause. The review is now keyed by the pause as well.
 */
describe("group review is keyed by pause", () => {
  it("shows the second pause's phase, not the cached first one", async () => {
    let pause = { pausedAt: "2026-07-01T10:00:00.000Z", phase: "Alpha phase" };
    server.use(
      http.get("*/agents/pending-approvals", () => HttpResponse.json([])),
      http.get("*/groups/pending-approvals", () =>
        HttpResponse.json([
          {
            conversationId: "gc-1",
            groupId: "grp1",
            userId: "u1",
            pausedAt: pause.pausedAt,
            pauseReason: "Phase requires approval",
            pauseType: "PHASE",
          },
        ]),
      ),
      http.get("*/groups/:groupId/conversations/gc-1/approval-status", () =>
        HttpResponse.json({
          groupConversationId: "gc-1",
          state: "AWAITING_APPROVAL",
          pausedAt: pause.pausedAt,
          pauseType: "PHASE",
          pausedPhaseName: pause.phase,
          originalQuestion: "Q",
        }),
      ),
    );
    const user = userEvent.setup();
    const { queryClient } = renderWithProviders(<ApprovalsPage />);

    await user.click(await screen.findByTestId("review-gc-1"));
    const context = await screen.findByTestId("group-review-context-gc-1");
    await waitFor(() => expect(context).toHaveTextContent("Alpha phase"));

    pause = { pausedAt: "2026-07-01T10:05:00.000Z", phase: "Beta phase" };
    await queryClient.invalidateQueries();

    await waitFor(() =>
      expect(screen.getByTestId("group-review-context-gc-1")).toHaveTextContent("Beta phase"),
    );
    expect(screen.getByTestId("group-review-context-gc-1")).not.toHaveTextContent("Alpha phase");
  });
});
