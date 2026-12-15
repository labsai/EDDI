import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from "vitest";
import { fireEvent, screen, waitFor } from "@testing-library/react";
import { http, HttpResponse } from "msw";
import { renderWithProviders, userEvent } from "@eddi/app-kit/test/test-utils";
import { server } from "@eddi/app-kit/test/mocks/server";
import { ChatPanel } from "@eddi/app-kit/components/chat/chat-panel";
import { chatConversation, useChatStore } from "@eddi/app-kit/hooks/use-chat";
import { useDebugStore } from "@eddi/app-kit/hooks/use-debug-events";
import { STOP_VERIFY_DELAYS_MS } from "@eddi/conversation";

/**
 * A stopped turn is discarded by the server: nothing of it is stored, and the
 * conversation settles EXECUTION_INTERRUPTED over the step BEFORE it. The
 * message and the partial reply stay on screen, so Edit, Regenerate and Undo
 * are offered on a turn the server does not have, and `/undo` and `/rerun`
 * act on "the last step", which is the turn before. They must not be sent.
 *
 * The backend here answers as EDDI does: a current-step read shows turn A's
 * step throughout (a say turn is stored only when it completes), READY while
 * B runs and EXECUTION_INTERRUPTED once B was cancelled.
 */
describe("ChatPanel: actions on a stopped turn the server did not store", () => {
  let streams: string[];
  let undos: number;
  let reruns: number;
  let cancelled: boolean;
  /** How the next stream after the stopped one answers. */
  let next: "whole" | "refuse" | "hang";

  beforeAll(() => {
    window.HTMLElement.prototype.scrollIntoView = vi.fn();
  });

  const frame = (name: string, data: unknown) =>
    `event: ${name}\ndata: ${typeof data === "string" ? data : JSON.stringify(data)}\n\n`;

  beforeEach(() => {
    streams = [];
    undos = 0;
    reruns = 0;
    cancelled = false;
    next = "whole";
    useChatStore.getState().reset();
    useDebugStore.getState().reset();
    useChatStore.getState().setSelectedAgent("agent1", "Support Bot");
    useChatStore.getState().setConversationId("conv1");
    useChatStore.getState().replaceMessages([
      { id: "a0", role: "agent", content: "Welcome", timestamp: 1, stepIndex: 0 },
      { id: "u1", role: "user", content: "Question A", timestamp: 2, stepIndex: 1 },
      { id: "a1", role: "agent", content: "Answer to A", timestamp: 3, stepIndex: 1 },
    ]);
    useChatStore.getState().setUndoRedo(true, false);
    chatConversation.setOptions({ stopVerifyDelaysMs: [0] });

    const encoder = new TextEncoder();
    server.use(
      http.get("*/agents/:agentId/profile", ({ params }) =>
        HttpResponse.json({
          agentId: String(params.agentId),
          reviewNotice: null,
          conversationControls: {
            undo: true, redo: true, attachments: true, rating: true, quickReplies: true, streaming: true, rawHtml: false,
          },
        }),
      ),
      http.post("*/agents/conv1/stream", async ({ request }) => {
        const body = (await request.json()) as { input: string };
        streams.push(body.input);
        if (streams.length === 1) {
          // Part of a reply, then nothing more until the client goes away.
          const open = new ReadableStream({
            start(controller) {
              controller.enqueue(encoder.encode(frame("token", "Half a re")));
            },
          });
          return new HttpResponse(open, { headers: { "Content-Type": "text/event-stream" } });
        }
        if (next === "refuse") {
          // Refused before it ran, as RestAgentEngineStreaming answers a turn it cannot queue.
          next = "whole";
          return HttpResponse.json({ error: "Conversation is busy" }, { status: 409 });
        }
        if (next === "hang") {
          const open = new ReadableStream({
            start(controller) {
              controller.enqueue(encoder.encode(frame("token", "Second try")));
            },
          });
          return new HttpResponse(open, { headers: { "Content-Type": "text/event-stream" } });
        }
        return new HttpResponse(
          frame("token", "Whole reply") +
            frame("done", {
              conversationState: "READY",
              undoAvailable: true,
              redoAvailable: false,
              conversationOutputs: [{ output: [{ type: "text", text: "Whole reply" }] }],
            }),
          { headers: { "Content-Type": "text/event-stream" } },
        );
      }),
      http.post("*/agents/conv1/cancel", () => {
        cancelled = true;
        return new HttpResponse(null, { status: 200 });
      }),
      http.post("*/agents/conv1/undo", () => {
        undos += 1;
        return new HttpResponse(null, { status: 200 });
      }),
      http.post("*/agents/conv1/rerun", () => {
        reruns += 1;
        return new HttpResponse(null, { status: 200 });
      }),
      http.get("*/agents/conv1", () =>
        HttpResponse.json({
          conversationState: cancelled ? "EXECUTION_INTERRUPTED" : "READY",
          undoAvailable: true,
          redoAvailable: false,
          conversationSteps: [
            { timestamp: "t0", conversationStep: [{ key: "output:text:0", value: "Welcome", timestamp: "t0" }] },
            {
              timestamp: "t1",
              conversationStep: [
                { key: "input:initial", value: "Question A", timestamp: "t1" },
                { key: "output:text:0", value: "Answer to A", timestamp: "t1" },
              ],
            },
          ],
          conversationOutputs: [
            { output: [{ type: "text", text: "Welcome" }] },
            { input: "Question A", output: [{ type: "text", text: "Answer to A" }] },
          ],
        }),
      ),
    );
  });

  afterEach(() => {
    chatConversation.setOptions({ stopVerifyDelaysMs: STOP_VERIFY_DELAYS_MS });
  });

  /** Send "Question B", stop it while its reply streams, and wait until the stop is settled. */
  async function sendAndStop() {
    const user = userEvent.setup();
    renderWithProviders(<ChatPanel />);
    // The agent's profile has settled once the last turn's actions are offered.
    await screen.findByTestId("edit-last");
    await user.type(screen.getByTestId("chat-input"), "Question B");
    await waitFor(() => expect(screen.getByTestId("chat-send")).toBeEnabled());
    await user.click(screen.getByTestId("chat-send"));
    await screen.findByText("Half a re");
    fireEvent.click(await screen.findByTestId("chat-stop"));
    await waitFor(() => expect(screen.getByTestId("chat-notice")).toHaveTextContent(/were not saved/));
    return user;
  }

  it("Edit hands the stopped message back without undoing the turn before it", async () => {
    await sendAndStop();
    fireEvent.click(await screen.findByTestId("edit-last"));

    const input = screen.getByTestId("chat-input") as HTMLTextAreaElement;
    await waitFor(() => expect(input.value).toBe("Question B"));
    expect(undos).toBe(0);
    expect(screen.queryByText("Half a re")).not.toBeInTheDocument();
    // The stored turn is untouched, on the server and on screen.
    expect(screen.getByText("Answer to A")).toBeInTheDocument();
  });

  it("Regenerate sends the stopped message again instead of rerunning the turn before it", async () => {
    await sendAndStop();
    fireEvent.click(await screen.findByTestId("regenerate-last"));

    expect(await screen.findByText("Whole reply")).toBeInTheDocument();
    expect(reruns).toBe(0);
    expect(streams).toEqual(["Question B", "Question B"]);
    expect(screen.getByText("Answer to A")).toBeInTheDocument();
    expect(screen.getAllByText("Question B")).toHaveLength(1);
  });

  /** Send a message the server refuses, after the stop: it is withdrawn and its text handed back. */
  async function sendRefused(user: Awaited<ReturnType<typeof sendAndStop>>) {
    next = "refuse";
    const input = screen.getByTestId("chat-input") as HTMLTextAreaElement;
    await user.type(input, "Question C");
    await waitFor(() => expect(screen.getByTestId("chat-send")).toBeEnabled());
    await user.click(screen.getByTestId("chat-send"));
    await waitFor(() => expect(streams).toEqual(["Question B", "Question C"]));
    await waitFor(() => expect(screen.queryByText("Question C")).not.toBeInTheDocument());
    await waitFor(() => expect(useChatStore.getState().isProcessing).toBe(false));
    await user.clear(input);
  }

  it("after a refused send, Edit still hands the stopped message back without undoing the turn before it", async () => {
    const user = await sendAndStop();
    await sendRefused(user);
    fireEvent.click(await screen.findByTestId("edit-last"));

    const input = screen.getByTestId("chat-input") as HTMLTextAreaElement;
    await waitFor(() => expect(input.value).toBe("Question B"));
    expect(undos).toBe(0);
    expect(screen.queryByText("Half a re")).not.toBeInTheDocument();
    expect(screen.getByText("Answer to A")).toBeInTheDocument();
  });

  it("after a refused send, Regenerate still sends the stopped message again instead of rerunning the turn before it", async () => {
    const user = await sendAndStop();
    await sendRefused(user);
    fireEvent.click(await screen.findByTestId("regenerate-last"));

    expect(await screen.findByText("Whole reply")).toBeInTheDocument();
    expect(reruns).toBe(0);
    expect(streams).toEqual(["Question B", "Question C", "Question B"]);
  });

  it("a stopped message sent again by Regenerate can be stopped while it streams", async () => {
    await sendAndStop();
    next = "hang";
    fireEvent.click(await screen.findByTestId("regenerate-last"));

    await screen.findByText("Second try");
    fireEvent.click(await screen.findByTestId("chat-stop"));
    await waitFor(() => expect(screen.queryByTestId("chat-stop")).not.toBeInTheDocument());
    expect(reruns).toBe(0);
  });

  it("offers neither Edit nor Regenerate on a turn flagged discarded that the controller holds no record of", async () => {
    // Both would go to /undo and /rerun, which act on the turn before it.
    useChatStore.getState().replaceMessages([
      ...useChatStore.getState().messages,
      { id: "u2", role: "user", content: "Question B", timestamp: 4, discarded: true },
      { id: "a2", role: "agent", content: "Half a re", timestamp: 5, discarded: true },
    ]);
    renderWithProviders(<ChatPanel />);
    await screen.findByText("Half a re");
    // The profile has settled: undo is offered for the stored turn.
    await screen.findByTestId("undo-btn");
    expect(chatConversation.discardedTurn).toBeNull();
    expect(screen.queryByTestId("edit-last")).not.toBeInTheDocument();
    expect(screen.queryByTestId("regenerate-last")).not.toBeInTheDocument();
  });

  it("Undo takes the stopped turn off the screen first, and only then the stored turn", async () => {
    await sendAndStop();
    fireEvent.click(await screen.findByTestId("undo-btn"));

    await waitFor(() => expect(screen.queryByText("Question B")).not.toBeInTheDocument());
    expect(undos).toBe(0);
    expect(screen.getByText("Answer to A")).toBeInTheDocument();

    fireEvent.click(screen.getByTestId("undo-btn"));
    await waitFor(() => expect(undos).toBe(1));
  });
});
