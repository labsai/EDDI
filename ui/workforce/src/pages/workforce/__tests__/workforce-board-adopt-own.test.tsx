import { describe, it, expect, afterEach } from "vitest";
import { screen, waitFor } from "@testing-library/react";
import { http, HttpResponse } from "msw";
import { renderPage } from "@eddi/app-kit/test/test-utils";
import { server } from "@eddi/app-kit/test/mocks/server";
import { useGroupStreamStore } from "@eddi/app-kit/hooks/use-group-discussion-stream";
import { WorkforceBoard } from "@/pages/workforce/workforce-board";

class ResizeObserverMock {
  observe() {}
  unobserve() {}
  disconnect() {}
}
window.ResizeObserver = ResizeObserverMock;

afterEach(() => useGroupStreamStore.getState().resetStream("grp1"));

/**
 * After a reload the board adopts the most recent still-running discussion. For
 * an administrator the unfiltered session list is every user's
 * (RestGroupConversation: the owner filter applies only with mine=true or for a
 * non-admin), so the board opened another user's live discussion as its own.
 * The list here answers as the backend does for an admin.
 */
describe("WorkforceBoard: which running discussion a reload adopts", () => {
  function sessions({ others, mine }: { others: object[]; mine: object[] }) {
    const requested: (string | null)[] = [];
    server.use(
      http.get("*/groups/:groupId/conversations", ({ request }) => {
        const own = new URL(request.url).searchParams.get("mine");
        requested.push(own);
        return HttpResponse.json(own === "true" ? mine : [...others, ...mine]);
      }),
    );
    return requested;
  }
  const running = (id: string, userId: string) => ({
    id,
    groupId: "grp1",
    userId,
    state: "IN_PROGRESS",
    originalQuestion: `${userId}'s question`,
    created: new Date().toISOString(),
    lastModified: new Date().toISOString(),
  });

  /** Every session's document reads as running, so an adopted one shows as live. */
  function documentsRunning() {
    server.use(
      http.get("*/groups/:groupId/conversations/:gcId", ({ params }) =>
        HttpResponse.json({ ...running(String(params.gcId), "someone"), transcript: [], availableActions: [] }),
      ),
    );
  }

  it("does not adopt another user's running discussion", async () => {
    documentsRunning();
    const requested = sessions({ others: [running("gc-u", "ursula")], mine: [] });
    renderPage("/workforce/grp1?version=1", <WorkforceBoard />, "/workforce/:boardId");

    await waitFor(() => expect(requested).toContain("true"));
    // Long enough for an adoption and its document read to have landed.
    await new Promise((r) => setTimeout(r, 300));
    // The admin's own board: an open composer, no live discussion of someone else's.
    await waitFor(() => expect(screen.getByRole("textbox")).toBeEnabled());
    expect(screen.queryByTestId("board-live-badge")).not.toBeInTheDocument();
    expect(screen.queryByTestId("board-stop-btn")).not.toBeInTheDocument();
  });

  it("still adopts the caller's own running discussion", async () => {
    documentsRunning();
    sessions({ others: [running("gc-u", "ursula")], mine: [running("gc-own", "admin")] });
    renderPage("/workforce/grp1?version=1", <WorkforceBoard />, "/workforce/:boardId");

    expect(await screen.findByTestId("board-live-badge")).toHaveTextContent(/in progress/i);
    // Adopted as the discussion on screen: it can be stopped from here.
    expect(await screen.findByTestId("board-stop-btn")).toBeInTheDocument();
  });
});
