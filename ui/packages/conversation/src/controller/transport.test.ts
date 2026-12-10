import { describe, expect, it, vi } from "vitest";
import { createConversationTransport, type ConversationCalls } from "./transport";

describe("createConversationTransport", () => {
  it("opts its streams in to stream_retracted: the controller handles it", async () => {
    const sendMessageStreaming = vi.fn(async function* () {});
    const calls = () => ({ sendMessageStreaming }) as unknown as ConversationCalls;
    const transport = createConversationTransport({ environment: "production", agentId: "a1" }, calls);
    const signal = new AbortController().signal;

    const events = transport.stream?.("c1", "hi", { context: undefined, signal });
    expect(events).toBeDefined();
    await events?.[Symbol.asyncIterator]().next();

    expect(sendMessageStreaming).toHaveBeenCalledWith("c1", "hi", { context: undefined, signal, retractable: true });
  });
});
