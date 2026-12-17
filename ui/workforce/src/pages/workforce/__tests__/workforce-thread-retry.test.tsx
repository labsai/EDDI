/* eslint-disable @typescript-eslint/no-explicit-any */
import { describe, it, expect, beforeEach, vi } from "vitest";
import { screen, waitFor } from "@testing-library/react";
import { renderPage, userEvent } from "@eddi/app-kit/test/test-utils";

import * as useGroupsHook from "@eddi/app-kit/hooks/use-groups";
import * as useWorkforceThreadsHook from "@/hooks/use-workforce-threads";
import * as chatApi from "@eddi/app-kit/lib/api/chat";

import { WorkforceThread } from "@/pages/workforce/workforce-thread";

/**
 * What a retry does with the question that produced a failed turn.
 *
 * The rule is not the same in both directions, which is why it is worth a
 * test: a turn that produced nothing has its question withdrawn and re-sent,
 * so exactly one copy survives; a turn that streamed part of an answer keeps
 * it, because the partial reply is still on screen underneath and a retry that
 * removed the question would leave that half-answer stranded above the next
 * one.
 */

class ResizeObserverMock {
  observe() {}
  unobserve() {}
  disconnect() {}
}
window.ResizeObserver = ResizeObserverMock;
window.HTMLElement.prototype.scrollIntoView = vi.fn();
window.HTMLElement.prototype.scrollTo = vi.fn();

function setupMocks(stream: () => AsyncGenerator<any>) {
  vi.spyOn(useWorkforceThreadsHook, "useWorkforceThreads").mockReturnValue({
    getThread: () => null,
    registerThread: vi.fn(),
    updateActivity: vi.fn(),
  } as any);
  vi.spyOn(useGroupsHook, "useGroup").mockReturnValue({
    data: {
      id: "board1",
      name: "Board",
      members: [{ agentId: "agent1", displayName: "Test Agent" }],
    },
  } as any);
  vi.spyOn(chatApi, "startConversation").mockResolvedValue("conv-1");
  vi.spyOn(chatApi, "readConversation").mockResolvedValue({
    conversationSteps: [],
  } as any);
  return (vi.spyOn(chatApi, "sendMessageStreaming") as any).mockImplementation(stream);
}

async function renderAndSend(text: string) {
  renderPage(
    "/workforce/board1/thread/agent1",
    <WorkforceThread />,
    "/workforce/:boardId/thread/:memberId",
  );
  await waitFor(() => {
    expect(screen.getByRole("textbox")).not.toBeDisabled();
  });
  const user = userEvent.setup();
  await user.type(screen.getByRole("textbox"), text);
  await user.keyboard("{Enter}");
}

function countOf(text: string) {
  return screen.queryAllByText(text).length;
}

describe("WorkforceThread – retry after a failed turn", () => {
  beforeEach(() => {
    vi.clearAllMocks();
  });

  it("keeps the question once tokens have arrived, so the partial reply stays under it", async () => {
    let call = 0;
    setupMocks(async function* () {
      call += 1;
      if (call === 1) {
        yield { type: "token", data: "Half an ans" };
        yield { type: "error", data: JSON.stringify({ message: "upstream died" }) };
      } else {
        yield { type: "token", data: "The whole answer" };
        yield { type: "done", data: "" };
      }
    });

    await renderAndSend("Why did it break?");
    await waitFor(() => expect(screen.getByText(/upstream died/i)).toBeInTheDocument());
    expect(countOf("Half an ans")).toBe(1);

    await userEvent.setup().click(screen.getByRole("button", { name: /retry/i }));

    // The failed attempt stays whole: its question, then the half-answer it
    // produced, then the retry's question. Withdrawing the first question is
    // what would strand "Half an ans" above the retry instead of below the
    // attempt that produced it.
    await waitFor(() => expect(screen.getByText("The whole answer")).toBeInTheDocument());
    expect(countOf("Why did it break?")).toBe(2);

    const [firstAsk, secondAsk] = screen.getAllByText("Why did it break?");
    const partial = screen.getByText("Half an ans");
    expect(firstAsk).toBeDefined();
    expect(secondAsk).toBeDefined();
    // `compareDocumentPosition` returns a bitmask, so test the bit.
    const precedes = (a: Element, b: Element) =>
      (a.compareDocumentPosition(b) & Node.DOCUMENT_POSITION_FOLLOWING) !== 0;
    expect(precedes(firstAsk!, partial)).toBe(true);
    expect(precedes(partial, secondAsk!)).toBe(true);
  });

  it("takes the question back when a paused conversation refused the send", async () => {
    // A 409 means the backend never received the message, so leaving it in the
    // transcript would show as sent something that was not. There is no Retry
    // on a paused error either: the way forward is the approvals queue.
    // Not a generator: `sendMessageStreaming` rejects before it yields, which
    // is what a 409 on the send itself looks like.
    setupMocks((() => {
      throw { status: 409, message: "conversation is paused" };
    }) as never);
    // A 409 is a pause only when the conversation reads AWAITING_HUMAN (the
    // controller reads it; a busy or changed conversation is a plain refusal).
    vi.spyOn(chatApi, "readConversation").mockResolvedValue({
      conversationSteps: [],
      conversationState: "AWAITING_HUMAN",
    } as any);

    await renderAndSend("Why did it break?");

    await waitFor(() => expect(screen.getByText(/paused waiting/i)).toBeInTheDocument());
    expect(countOf("Why did it break?")).toBe(0);
    expect(screen.getByTestId("thread-review-approvals")).toBeInTheDocument();
    expect(screen.queryByTestId("thread-retry")).toBeNull();
  });


  it("a pause signalled after part of the reply keeps the question and the partial reply", async () => {
    // The turn ran: withdrawing the question from under its half-answer and
    // saying "not sent" would be untrue.
    setupMocks(async function* () {
      yield { type: "token", data: "Half an ans" };
      yield { type: "error", data: JSON.stringify({ message: "waiting", code: "awaiting_approval" }) };
    });

    await renderAndSend("Why did it break?");

    await waitFor(() => expect(screen.getByText(/paused waiting/i)).toBeInTheDocument());
    expect(screen.getByTestId("thread-send-error")).not.toHaveTextContent(/was not sent/i);
    expect(countOf("Why did it break?")).toBe(1);
    expect(countOf("Half an ans")).toBe(1);
    expect(screen.getByTestId("thread-review-approvals")).toBeInTheDocument();
  });

  it("a 409 that is not a pause is a plain refusal: the question comes back, a Retry is offered", async () => {
    setupMocks((() => {
      throw { status: 409, message: "processing another turn" };
    }) as never);
    vi.spyOn(chatApi, "readConversation").mockResolvedValue({
      conversationSteps: [],
      conversationState: "IN_PROGRESS",
    } as any);

    await renderAndSend("Why did it break?");

    await waitFor(() => expect(screen.getByTestId("thread-send-error")).toHaveTextContent(/busy|waiting on a decision/i));
    expect(screen.getByTestId("thread-send-error")).not.toHaveTextContent(/paused waiting/i);
    expect(countOf("Why did it break?")).toBe(0);
    expect(screen.getByTestId("thread-retry")).toBeInTheDocument();
    expect(screen.queryByTestId("thread-review-approvals")).toBeNull();
  });

  it("a 408 keeps the question (the server may still finish it) and Retry sends it again with the SAME Idempotency-Key", async () => {
    let call = 0;
    const keys: Array<string | undefined> = [];
    const stream = setupMocks(async function* (...args: unknown[]) {
      call += 1;
      keys.push((args[5] as { idempotencyKey?: string } | undefined)?.idempotencyKey);
      if (call === 1) throw { status: 408, message: "timeout" };
      yield { type: "token", data: "Done now" };
      yield { type: "done", data: JSON.stringify({ conversationState: "READY", conversationOutputs: [{ output: [{ type: "text", text: "Done now" }] }] }) };
    });
    void stream;

    await renderAndSend("Slow question");

    await waitFor(() => expect(screen.getByTestId("thread-send-error")).toHaveTextContent(/No answer has arrived yet/i));
    // Not withdrawn: the user can see what they sent.
    expect(countOf("Slow question")).toBe(1);

    await userEvent.setup().click(screen.getByTestId("thread-retry"));
    await waitFor(() => expect(screen.getByText("Done now")).toBeInTheDocument());
    expect(keys).toHaveLength(2);
    expect(keys[0]).toBeTruthy();
    expect(keys[1]).toBe(keys[0]);
  });

  it("announces the controller's notices in a polite live region (a 410: the conversation has ended)", async () => {
    setupMocks((() => {
      throw { status: 410, message: "gone" };
    }) as never);

    await renderAndSend("Anyone there?");

    await waitFor(() => expect(screen.getByTestId("thread-notice-live")).toHaveTextContent(/has ended/i));
    const region = screen.getByTestId("thread-notice-live");
    expect(region).toHaveAttribute("aria-live", "polite");
    expect(region).toHaveAttribute("role", "status");
  });

  it("announces a repeated notice again: the same words are a new node in the live region", async () => {
    setupMocks(async function* () {
      yield { type: "done", data: JSON.stringify({ conversationState: "READY", conversationOutputs: [] }) };
    });

    await renderAndSend("First");
    await waitFor(() => expect(screen.getByTestId("thread-notice-live")).toHaveTextContent(/without giving an answer/i));
    const firstNode = screen.getByTestId("thread-notice-live").firstChild;

    await userEvent.setup().type(screen.getByRole("textbox"), "Second");
    await userEvent.setup().keyboard("{Enter}");
    await waitFor(() => expect(screen.getAllByText(/without giving an answer/i).length).toBeGreaterThanOrEqual(3));
    const region = screen.getByTestId("thread-notice-live");
    expect(region).toHaveTextContent(/without giving an answer/i);
    expect(region.firstChild).not.toBe(firstNode);
  });

  it("offers no Retry for a turn whose result cannot be saved by sending it again (retryable: false)", async () => {
    setupMocks(async function* () {
      yield {
        type: "error",
        data: JSON.stringify({
          code: "TURN_NOT_STORED",
          reason: "conversation_too_large",
          retryable: false,
          message: "not stored",
        }),
      };
    });

    await renderAndSend("One more thing");

    await waitFor(() => expect(screen.getByTestId("thread-send-error")).toBeInTheDocument());
    expect(screen.queryByTestId("thread-retry")).toBeNull();
    expect(screen.getByTestId("thread-dismiss-error")).toBeInTheDocument();
  });

  it("withdraws and re-sends the question when the turn produced nothing", async () => {
    let call = 0;
    setupMocks(async function* () {
      call += 1;
      if (call === 1) {
        yield { type: "error", data: JSON.stringify({ message: "upstream died" }) };
      } else {
        yield { type: "token", data: "Second time lucky" };
        yield { type: "done", data: "" };
      }
    });

    await renderAndSend("Why did it break?");
    await waitFor(() => expect(screen.getByText(/upstream died/i)).toBeInTheDocument());

    await userEvent.setup().click(screen.getByRole("button", { name: /retry/i }));

    await waitFor(() => expect(screen.getByText("Second time lucky")).toBeInTheDocument());
    expect(countOf("Why did it break?")).toBe(1);
  });
});
