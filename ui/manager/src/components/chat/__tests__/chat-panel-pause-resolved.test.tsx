import { beforeAll, beforeEach, describe, expect, it, vi } from "vitest";
import { screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { http, HttpResponse } from "msw";
import { renderWithProviders } from "@eddi/app-kit/test/test-utils";
import { server } from "@eddi/app-kit/test/mocks/server";
import * as chatApi from "@eddi/app-kit/lib/api/chat";
import { ChatPanel } from "@eddi/app-kit/components/chat/chat-panel";
import { clearChatPause, useChatStore } from "@eddi/app-kit/hooks/use-chat";

/**
 * A pause decided elsewhere, then a next turn that pauses again.
 *
 * The notice's onResolved used to clear only the banner. The controller still
 * held AWAITING_HUMAN as the state before the next send, so a second turn that
 * paused read exactly like one the server dropped into a paused conversation:
 * its message was withdrawn, "…was not sent" appeared, and the panel never
 * showed the new pause.
 *
 * The notice's own watch polls approval-status every few seconds; here it is a
 * button that reports the resolution, which is all the panel sees of it.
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

const DESCRIPTORS = "descriptors";

function snapshot(conversationState: string, text: string) {
  return {
    agentId: "agent1",
    agentVersion: 1,
    conversationId: "conv-1",
    conversationState,
    environment: "production",
    conversationSteps: [],
    conversationOutputs: [{ output: [{ type: "text", text }] }],
  };
}

describe("ChatPanel — a pause resolved elsewhere, then a second pause", () => {
  beforeAll(() => {
    window.HTMLElement.prototype.scrollIntoView = vi.fn();
  });

  beforeEach(() => {
    vi.restoreAllMocks();
    useChatStore.getState().reset();
    useChatStore.setState({ streamingEnabled: false });
    server.use(
      http.get("*/agents/:conversationId", ({ params }) =>
        params.conversationId === DESCRIPTORS ? undefined : HttpResponse.json(snapshot("READY", "Welcome")),
      ),
    );
  });

  it("shows the second turn as paused and keeps its message", async () => {
    const send = vi
      .spyOn(chatApi, "sendMessage")
      .mockResolvedValueOnce(snapshot("AWAITING_HUMAN", "Waiting for approval one") as never)
      .mockResolvedValueOnce(snapshot("AWAITING_HUMAN", "Waiting for approval two") as never);

    renderWithProviders(<ChatPanel />, {
      initialRoute: "/manage/chat?agentId=agent1&conversationId=conv-1",
    });
    await waitFor(() => expect(useChatStore.getState().conversationId).toBe("conv-1"));
    await waitFor(() => expect(screen.getByRole("textbox")).not.toBeDisabled());
    const user = userEvent.setup();

    await user.type(screen.getByRole("textbox"), "first request");
    await user.keyboard("{Enter}");
    await waitFor(() => expect(useChatStore.getState().isPaused).toBe(true));
    expect(screen.getByTestId("chat-pause-banner")).toBeInTheDocument();

    await user.click(screen.getByRole("button", { name: "resolved elsewhere" }));
    expect(useChatStore.getState().isPaused).toBe(false);
    expect(useChatStore.getState().conversationState).not.toBe("AWAITING_HUMAN");

    await waitFor(() => expect(screen.getByRole("textbox")).not.toBeDisabled());
    await user.type(screen.getByRole("textbox"), "second request");
    await user.keyboard("{Enter}");

    await waitFor(() => expect(send).toHaveBeenCalledTimes(2));
    await waitFor(() => expect(useChatStore.getState().isPaused).toBe(true));
    expect(screen.getByTestId("chat-pause-banner")).toBeInTheDocument();
    expect(screen.getByText("second request")).toBeInTheDocument();
    expect(screen.getByText("Waiting for approval two")).toBeInTheDocument();
    expect(screen.queryByText(/was not sent/i)).toBeNull();
  });
});

/**
 * Approved in the inbox (or by the timeout policy): the decider's /resume runs
 * the turn, on no stream this page holds. The notice reports the pause resolved
 * as soon as approval-status reads IN_PROGRESS. Clearing only the banner left
 * the reply off screen until a reload and unlocked the composer under a turn
 * that was still running.
 */
describe("ChatPanel — a pause approved elsewhere", () => {
  beforeAll(() => {
    window.HTMLElement.prototype.scrollIntoView = vi.fn();
  });

  beforeEach(() => {
    vi.restoreAllMocks();
    useChatStore.getState().reset();
    useChatStore.setState({ streamingEnabled: false });
  });

  /** A full read as the backend answers it: one step per output, the paused turn last. */
  function conversation(conversationState: string, reply: string) {
    return {
      ...snapshot(conversationState, reply),
      conversationSteps: [
        { conversationStep: [{ key: "output:text:0", value: "Welcome" }] },
        { conversationStep: [{ key: "input:initial", value: "Refund my order" }, { key: "output:text:0", value: reply }] },
      ],
      conversationOutputs: [
        { output: [{ type: "text", text: "Welcome" }] },
        { input: "Refund my order", output: [{ type: "text", text: reply }] },
      ],
    };
  }

  it("keeps the composer locked while the resumed turn runs, then shows its reply", async () => {
    // What the conversation reads as: paused, then running the approved turn, then done.
    let phase: "paused" | "running" | "done" = "paused";
    server.use(
      http.get("*/agents/:conversationId", ({ params }) => {
        if (params.conversationId === DESCRIPTORS) return undefined;
        if (phase === "paused") return HttpResponse.json(conversation("AWAITING_HUMAN", "Waiting for approval"));
        if (phase === "running") return HttpResponse.json(conversation("IN_PROGRESS", "Waiting for approval"));
        return HttpResponse.json(conversation("READY", "Refund issued: 42 EUR"));
      }),
    );
    renderWithProviders(<ChatPanel />, {
      initialRoute: "/manage/chat?agentId=agent1&conversationId=conv-1",
    });
    await waitFor(() => expect(useChatStore.getState().isPaused).toBe(true));
    const user = userEvent.setup();

    phase = "running";
    await user.click(screen.getByRole("button", { name: "resolved elsewhere" }));
    // Still running: the turn is shown as in progress, so nothing is sent into it.
    await waitFor(() => expect(useChatStore.getState().isProcessing).toBe(true));
    expect(screen.queryByTestId("chat-send")).not.toBeInTheDocument();

    phase = "done";
    expect(await screen.findByText("Refund issued: 42 EUR", {}, { timeout: 5000 })).toBeInTheDocument();
    await waitFor(() => expect(useChatStore.getState().isProcessing).toBe(false));
  });

  it("shows the reply at once when the resumed turn had already finished", async () => {
    let decided = false;
    server.use(
      http.get("*/agents/:conversationId", ({ params }) => {
        if (params.conversationId === DESCRIPTORS) return undefined;
        return HttpResponse.json(
          decided ? conversation("READY", "Refund issued: 42 EUR") : conversation("AWAITING_HUMAN", "Waiting for approval"),
        );
      }),
    );
    renderWithProviders(<ChatPanel />, {
      initialRoute: "/manage/chat?agentId=agent1&conversationId=conv-1",
    });
    await waitFor(() => expect(useChatStore.getState().isPaused).toBe(true));

    decided = true;
    await userEvent.setup().click(screen.getByRole("button", { name: "resolved elsewhere" }));
    expect(await screen.findByText("Refund issued: 42 EUR")).toBeInTheDocument();
  });

  it("follows one pause once, though both the notice and the decision report it", async () => {
    let decided = false;
    let readsAfterDecision = 0;
    server.use(
      http.get("*/agents/:conversationId", ({ params }) => {
        if (params.conversationId === DESCRIPTORS) return undefined;
        if (decided) readsAfterDecision++;
        return HttpResponse.json(
          decided ? conversation("READY", "Refund issued: 42 EUR") : conversation("AWAITING_HUMAN", "Waiting for approval"),
        );
      }),
    );
    renderWithProviders(<ChatPanel />, {
      initialRoute: "/manage/chat?agentId=agent1&conversationId=conv-1",
    });
    await waitFor(() => expect(useChatStore.getState().isPaused).toBe(true));

    decided = true;
    // The notice sees the pause resolved, and the decision made from this page
    // (useResumeConversation.onSuccess) reports the same pause.
    await userEvent.setup().click(screen.getByRole("button", { name: "resolved elsewhere" }));
    clearChatPause("conv-1");

    expect(await screen.findByText("Refund issued: 42 EUR")).toBeInTheDocument();
    await waitFor(() => expect(useChatStore.getState().isProcessing).toBe(false));
    await new Promise((resolve) => setTimeout(resolve, 100));
    expect(readsAfterDecision).toBe(1);
  });
});
