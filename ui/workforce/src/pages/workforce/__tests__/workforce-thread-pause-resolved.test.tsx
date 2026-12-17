/* eslint-disable @typescript-eslint/no-explicit-any */
import { describe, it, expect, beforeEach, vi } from "vitest";
import { screen, waitFor } from "@testing-library/react";
import { renderPage, userEvent } from "@eddi/app-kit/test/test-utils";

import * as useGroupsHook from "@eddi/app-kit/hooks/use-groups";
import * as useWorkforceThreadsHook from "@/hooks/use-workforce-threads";
import * as chatApi from "@eddi/app-kit/lib/api/chat";

import { WorkforceThread } from "../workforce-thread";

/**
 * A pause decided elsewhere, then a next turn that pauses again.
 *
 * The thread's onResolved used to clear only its error. The controller still
 * held AWAITING_HUMAN, so the second pausing turn read like one the server had
 * dropped: the question was withdrawn, the controller said it was not sent, and
 * the thread never raised its pause notice.
 *
 * The notice's own approval-status watch is replaced by a button that reports
 * the resolution, which is all the thread sees of it.
 */
vi.mock("@eddi/app-kit/components/hitl/pause-notice", () => ({
  PauseNotice: ({ onResolved, testIdBase }: { onResolved: () => void; testIdBase?: string }) => (
    <div data-testid={`${testIdBase}-banner`}>
      <button type="button" onClick={onResolved}>
        resolved elsewhere
      </button>
    </div>
  ),
}));

class ResizeObserverMock {
  observe() {}
  unobserve() {}
  disconnect() {}
}
window.ResizeObserver = ResizeObserverMock;
window.HTMLElement.prototype.scrollIntoView = vi.fn();
window.HTMLElement.prototype.scrollTo = vi.fn();

const pausedDone = (text: string) => ({
  type: "done",
  data: JSON.stringify({ conversationState: "AWAITING_HUMAN", conversationOutputs: [{ output: [text] }] }),
});

describe("WorkforceThread – a pause resolved elsewhere, then a second pause", () => {
  beforeEach(() => {
    vi.clearAllMocks();
    vi.spyOn(useWorkforceThreadsHook, "useWorkforceThreads").mockReturnValue({
      getThread: () => null,
      registerThread: vi.fn(),
      updateActivity: vi.fn(),
    } as any);
    vi.spyOn(useGroupsHook, "useGroup").mockReturnValue({
      data: { id: "board1", name: "Board", members: [{ agentId: "agent1", displayName: "Test Agent" }] },
    } as any);
    vi.spyOn(chatApi, "startConversation").mockResolvedValue("conv-1");
    vi.spyOn(chatApi, "readConversation").mockResolvedValue({ conversationSteps: [] } as any);
  });

  it("raises the pause notice again and keeps the second question", async () => {
    let call = 0;
    (vi.spyOn(chatApi, "sendMessageStreaming") as any).mockImplementation(async function* () {
      call += 1;
      yield pausedDone(call === 1 ? "Awaiting approval one" : "Awaiting approval two");
    });

    renderPage("/workforce/board1/thread/agent1", <WorkforceThread />, "/workforce/:boardId/thread/:memberId");
    await waitFor(() => expect(screen.getByTestId("thread-input")).not.toBeDisabled());
    const user = userEvent.setup();

    await user.type(screen.getByTestId("thread-input"), "first question");
    await user.keyboard("{Enter}");
    await waitFor(() => expect(screen.getByTestId("thread-pause-banner")).toBeInTheDocument());

    await user.click(screen.getByRole("button", { name: "resolved elsewhere" }));
    await waitFor(() => expect(screen.queryByTestId("thread-pause-banner")).toBeNull());

    await waitFor(() => expect(screen.getByTestId("thread-input")).not.toBeDisabled());
    await user.type(screen.getByTestId("thread-input"), "second question");
    await user.keyboard("{Enter}");

    await waitFor(() => expect(call).toBe(2));
    await waitFor(() => expect(screen.getByTestId("thread-pause-banner")).toBeInTheDocument());
    expect(screen.getByText("second question")).toBeInTheDocument();
    expect(screen.getByText("Awaiting approval two")).toBeInTheDocument();
    expect(screen.queryByText(/was not sent/i)).toBeNull();
    expect(screen.queryByTestId("chat-notice")).toBeNull();
  });

  // Approved in the inbox: the approver's /resume runs the turn, on no stream
  // this thread holds. Clearing only the error left the reply off screen until
  // a reload, with the composer free under a turn that was still running.
  it("shows the resumed turn's reply once a pause decided elsewhere has run", async () => {
    (vi.spyOn(chatApi, "sendMessageStreaming") as any).mockImplementation(async function* () {
      yield pausedDone("Awaiting approval");
    });
    renderPage("/workforce/board1/thread/agent1", <WorkforceThread />, "/workforce/:boardId/thread/:memberId");
    await waitFor(() => expect(screen.getByTestId("thread-input")).not.toBeDisabled());
    const user = userEvent.setup();
    await user.type(screen.getByTestId("thread-input"), "refund my order");
    await user.keyboard("{Enter}");
    await waitFor(() => expect(screen.getByTestId("thread-pause-banner")).toBeInTheDocument());

    // Running the approved turn, then done.
    vi.spyOn(chatApi, "readConversation")
      .mockResolvedValueOnce({ conversationState: "IN_PROGRESS", conversationOutputs: [] } as any)
      .mockResolvedValue({
        conversationState: "READY",
        conversationOutputs: [{ output: [{ type: "text", text: "Refund issued: 42 EUR" }] }],
      } as any);
    await user.click(screen.getByRole("button", { name: "resolved elsewhere" }));

    expect(await screen.findByText("Refund issued: 42 EUR", {}, { timeout: 5000 })).toBeInTheDocument();
  });

  it("raises the pause notice when the turn resumed elsewhere pauses again", async () => {
    (vi.spyOn(chatApi, "sendMessageStreaming") as any).mockImplementation(async function* () {
      yield pausedDone("Awaiting approval one");
    });
    renderPage("/workforce/board1/thread/agent1", <WorkforceThread />, "/workforce/:boardId/thread/:memberId");
    await waitFor(() => expect(screen.getByTestId("thread-input")).not.toBeDisabled());
    const user = userEvent.setup();
    await user.type(screen.getByTestId("thread-input"), "refund my order");
    await user.keyboard("{Enter}");
    await waitFor(() => expect(screen.getByTestId("thread-pause-banner")).toBeInTheDocument());

    // Approved elsewhere; the resumed turn reached a second gated tool call.
    vi.spyOn(chatApi, "readConversation").mockResolvedValue({
      conversationState: "AWAITING_HUMAN",
      conversationOutputs: [{ output: [{ type: "text", text: "Awaiting approval two" }] }],
    } as any);
    await user.click(screen.getByRole("button", { name: "resolved elsewhere" }));

    expect(await screen.findByText("Awaiting approval two")).toBeInTheDocument();
    await waitFor(() => expect(screen.getByTestId("thread-pause-banner")).toBeInTheDocument());
  });

  it("renders a controller notice as a system line, without a copy button", async () => {
    // A turn dropped into a conversation the thread already holds as paused:
    // the controller withdraws it and writes its own notice.
    (vi.spyOn(chatApi, "sendMessageStreaming") as any).mockImplementation(async function* () {
      yield pausedDone("Awaiting approval");
    });
    renderPage("/workforce/board1/thread/agent1", <WorkforceThread />, "/workforce/:boardId/thread/:memberId");
    await waitFor(() => expect(screen.getByTestId("thread-input")).not.toBeDisabled());
    const user = userEvent.setup();
    await user.type(screen.getByTestId("thread-input"), "one");
    await user.keyboard("{Enter}");
    await waitFor(() => expect(screen.getByTestId("thread-pause-banner")).toBeInTheDocument());
    // Sent again while still paused (the composer stays enabled in the thread).
    await user.type(screen.getByTestId("thread-input"), "two");
    await user.keyboard("{Enter}");

    const notice = await screen.findByTestId("chat-notice");
    expect(notice).toHaveTextContent(/not sent/i);
    expect(notice.closest('[class~="group/msg"]')).toBeNull();
    expect(notice.querySelector("button")).toBeNull();
  });
});
