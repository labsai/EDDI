import { describe, it, expect, beforeEach, vi } from "vitest";
import { screen, waitFor } from "@testing-library/react";
import { renderPage } from "@eddi/app-kit/test/test-utils";
import * as useGroupsHook from "@eddi/app-kit/hooks/use-groups";
import * as useWorkforceThreadsHook from "@/hooks/use-workforce-threads";
import * as chatApi from "@eddi/app-kit/lib/api/chat";
import { WorkforceThread } from "../workforce-thread";

class ResizeObserverMock {
  observe() {}
  unobserve() {}
  disconnect() {}
}
window.ResizeObserver = ResizeObserverMock;
window.HTMLElement.prototype.scrollIntoView = vi.fn();
window.HTMLElement.prototype.scrollTo = vi.fn();

/**
 * A step as the backend stores it when the workflow has the templating step
 * (behavior -> output -> eddi://ai.labs.templating): OutputTemplateTask writes
 * the rendered item back into `output:text:<action>:<n>` and keeps the raw
 * template under `:preTemplated` and the rendered one under `:postTemplated`.
 * All three pass the simple snapshot's `output` prefix filter, in that order.
 */
const TEMPLATED_STEP = {
  timestamp: Date.now(),
  conversationStep: [
    { key: "actions", value: ["CONVERSATION_START"] },
    { key: "output:text:CONVERSATION_START:0", value: { type: "text", text: "Hello ada" } },
    { key: "output:text:CONVERSATION_START:0:preTemplated", value: { type: "text", text: "Hello {userInfo.userId}" } },
    { key: "output:text:CONVERSATION_START:0:postTemplated", value: { type: "text", text: "Hello ada" } },
  ],
};

beforeEach(() => {
  vi.restoreAllMocks();
});

describe("WorkforceThread: an output set rendered by the templating step", () => {
  it("shows the rendered text once, and never the template source", async () => {
    vi.spyOn(useWorkforceThreadsHook, "useWorkforceThreads").mockReturnValue({
      getThread: () => ({ conversationId: "conv-t", agentId: "agent1", agentName: "Test Agent", lastActivity: Date.now() }),
      registerThread: vi.fn(),
      updateActivity: vi.fn(),
    } as never);
    vi.spyOn(useGroupsHook, "useGroup").mockReturnValue({
      data: { id: "board1", name: "Board", members: [{ agentId: "agent1", displayName: "Test Agent" }] },
    } as never);
    vi.spyOn(chatApi, "readConversation").mockResolvedValue({
      conversationState: "READY",
      conversationSteps: [TEMPLATED_STEP],
    } as never);

    renderPage("/workforce/board1/thread/agent1", <WorkforceThread />, "/workforce/:boardId/thread/:memberId");

    await waitFor(() => expect(screen.getAllByText(/Hello ada/).length).toBeGreaterThan(0));
    // One bubble, holding the reply once.
    const bubbles = screen.getAllByText(/Hello ada/);
    expect(bubbles).toHaveLength(1);
    expect(bubbles[0]!.textContent!.match(/Hello ada/g)).toHaveLength(1);
    expect(screen.queryByText(/userInfo\.userId/)).not.toBeInTheDocument();
  });
});
