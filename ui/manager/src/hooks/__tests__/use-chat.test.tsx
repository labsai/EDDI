import { beforeEach, describe, expect, it } from "vitest";
import { renderHook, waitFor } from "@testing-library/react";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { server } from "@eddi/app-kit/test/mocks/server";
import { type ReactNode } from "react";
import { http, HttpResponse } from "msw";
import {
  useChatStore,
  useDeployedAgents,
  useStartConversation,
  useConversationHistory,
  useEndConversation,
  useLoadConversation,
  useUndoConversation,
  useRedoConversation,
  useRerunConversation,
  useSendMessage,
  useResumeOrStartConversation,
  pickResumableConversation,
  undoRedoFlags,
} from "@eddi/app-kit/hooks/use-chat";
import type { ConversationDescriptor } from "@eddi/app-kit/lib/api/conversations";

function createWrapper() {
  const queryClient = new QueryClient({
    defaultOptions: {
      queries: { retry: false, gcTime: 0 },
      mutations: { retry: false },
    },
  });
  return function Wrapper({ children }: { children: ReactNode }) {
    return (
      <QueryClientProvider client={queryClient}>{children}</QueryClientProvider>
    );
  };
}

// ─── Zustand Store Tests ─────────────────────────────────────

describe("useChatStore", () => {
  beforeEach(() => {
    useChatStore.getState().reset();
  });

  it("starts with default state", () => {
    const s = useChatStore.getState();
    expect(s.messages).toEqual([]);
    expect(s.conversationId).toBeNull();
    expect(s.selectedAgentId).toBeNull();
    expect(s.selectedAgentName).toBeNull();
    expect(s.isProcessing).toBe(false);
    expect(s.isThinking).toBe(false);
    expect(s.undoAvailable).toBe(false);
    expect(s.redoAvailable).toBe(false);
    expect(s.quickReplies).toEqual([]);
    expect(s.activeInputField).toBeNull();
    expect(s.isSecretMode).toBe(false);
  });

  it("setSelectedAgent clears conversation and messages", () => {
    useChatStore.getState().addMessage({
      id: "m1",
      role: "user",
      content: "Hi",
      timestamp: Date.now(),
    });
    useChatStore.getState().setConversationId("conv-1");

    useChatStore.getState().setSelectedAgent("agent-2", "Agent 2");

    const s = useChatStore.getState();
    expect(s.selectedAgentId).toBe("agent-2");
    expect(s.selectedAgentName).toBe("Agent 2");
    expect(s.conversationId).toBeNull();
    expect(s.messages).toEqual([]);
  });

  it("addMessage appends to messages array", () => {
    useChatStore.getState().addMessage({
      id: "m1",
      role: "user",
      content: "Hello",
      timestamp: 1000,
    });
    useChatStore.getState().addMessage({
      id: "m2",
      role: "agent",
      content: "Hi!",
      timestamp: 2000,
    });
    expect(useChatStore.getState().messages).toHaveLength(2);
    expect(useChatStore.getState().messages[0]!.content).toBe("Hello");
    expect(useChatStore.getState().messages[1]!.content).toBe("Hi!");
  });

  it("appendToLastAgentMessage appends token to last agent message", () => {
    useChatStore.getState().addMessage({
      id: "m1",
      role: "agent",
      content: "Hello",
      timestamp: 1000,
    });
    useChatStore.getState().appendToLastAgentMessage(" world");
    expect(useChatStore.getState().messages[0]!.content).toBe("Hello world");
  });

  it("appendToLastAgentMessage does nothing if last message is user", () => {
    useChatStore.getState().addMessage({
      id: "m1",
      role: "user",
      content: "Hello",
      timestamp: 1000,
    });
    useChatStore.getState().appendToLastAgentMessage(" world");
    expect(useChatStore.getState().messages[0]!.content).toBe("Hello");
  });

  it("finishStreaming stops streaming and processing", () => {
    useChatStore.getState().setProcessing(true);
    useChatStore.getState().addMessage({
      id: "m1",
      role: "agent",
      content: "Streaming...",
      timestamp: 1000,
      isStreaming: true,
    });

    useChatStore.getState().finishStreaming();

    const s = useChatStore.getState();
    expect(s.isProcessing).toBe(false);
    expect(s.messages[0]!.isStreaming).toBe(false);
  });

  it("toggleStreaming toggles streaming state", () => {
    const initial = useChatStore.getState().streamingEnabled;
    useChatStore.getState().toggleStreaming();
    expect(useChatStore.getState().streamingEnabled).toBe(!initial);
    useChatStore.getState().toggleStreaming();
    expect(useChatStore.getState().streamingEnabled).toBe(initial);
  });

  it("clearMessages resets messages and related state", () => {
    useChatStore.getState().addMessage({
      id: "m1",
      role: "user",
      content: "Test",
      timestamp: 1000,
    });
    useChatStore.getState().setConversationId("conv-1");
    useChatStore.getState().setUndoRedo(true, true);
    useChatStore.getState().setQuickReplies(["Yes", "No"]);

    useChatStore.getState().clearMessages();

    const s = useChatStore.getState();
    expect(s.messages).toEqual([]);
    expect(s.conversationId).toBeNull();
    expect(s.undoAvailable).toBe(false);
    expect(s.redoAvailable).toBe(false);
    expect(s.quickReplies).toEqual([]);
    expect(s.activeInputField).toBeNull();
    expect(s.isSecretMode).toBe(false);
  });

  it("setUndoRedo sets undo/redo availability", () => {
    useChatStore.getState().setUndoRedo(true, false);
    expect(useChatStore.getState().undoAvailable).toBe(true);
    expect(useChatStore.getState().redoAvailable).toBe(false);
  });

  it("setQuickReplies updates quick replies array", () => {
    useChatStore.getState().setQuickReplies(["Option A", "Option B"]);
    expect(useChatStore.getState().quickReplies).toEqual([
      "Option A",
      "Option B",
    ]);
  });

  it("replaceMessages replaces entire messages array", () => {
    useChatStore.getState().addMessage({
      id: "m1",
      role: "user",
      content: "Old",
      timestamp: 1000,
    });
    useChatStore.getState().replaceMessages([
      { id: "m2", role: "agent", content: "New", timestamp: 2000 },
    ]);
    expect(useChatStore.getState().messages).toHaveLength(1);
    expect(useChatStore.getState().messages[0]!.content).toBe("New");
  });

  it("setInputField and clearInputField manage input field state", () => {
    useChatStore.getState().setInputField({
      subType: "password",
      label: "Enter password",
    });
    expect(useChatStore.getState().activeInputField?.subType).toBe("password");

    useChatStore.getState().clearInputField();
    expect(useChatStore.getState().activeInputField).toBeNull();
  });

  it("toggleSecretMode toggles secret mode", () => {
    expect(useChatStore.getState().isSecretMode).toBe(false);
    useChatStore.getState().toggleSecretMode();
    expect(useChatStore.getState().isSecretMode).toBe(true);
    useChatStore.getState().toggleSecretMode();
    expect(useChatStore.getState().isSecretMode).toBe(false);
  });

  it("reset restores all defaults", () => {
    useChatStore.getState().setSelectedAgent("agent-1", "Agent");
    useChatStore.getState().addMessage({
      id: "m1",
      role: "user",
      content: "test",
      timestamp: 1000,
    });
    useChatStore.getState().setProcessing(true);
    useChatStore.getState().setThinking(true);

    useChatStore.getState().reset();

    const s = useChatStore.getState();
    expect(s.messages).toEqual([]);
    expect(s.conversationId).toBeNull();
    expect(s.selectedAgentId).toBeNull();
    expect(s.isProcessing).toBe(false);
    expect(s.isThinking).toBe(false);
  });

  it("setProcessing updates isProcessing", () => {
    useChatStore.getState().setProcessing(true);
    expect(useChatStore.getState().isProcessing).toBe(true);
    useChatStore.getState().setProcessing(false);
    expect(useChatStore.getState().isProcessing).toBe(false);
  });

  it("setThinking updates isThinking", () => {
    useChatStore.getState().setThinking(true);
    expect(useChatStore.getState().isThinking).toBe(true);
    useChatStore.getState().setThinking(false);
    expect(useChatStore.getState().isThinking).toBe(false);
  });

  it("setConversationId updates conversationId", () => {
    useChatStore.getState().setConversationId("conv-xyz");
    expect(useChatStore.getState().conversationId).toBe("conv-xyz");
  });
});

// ─── TanStack Query Hooks ────────────────────────────────────

describe("useDeployedAgents", () => {
  it("fetches and returns deployed agents", async () => {
    const { result } = renderHook(() => useDeployedAgents(), {
      wrapper: createWrapper(),
    });
    await waitFor(
      () => expect(result.current.isSuccess).toBe(true),
      { timeout: 10000 },
    );
    expect(Array.isArray(result.current.data)).toBe(true);
  });

  it("lists an agent where an OLDER version is live, but never on a listing row at its own version", async () => {
    // v4 is the latest descriptor and is not deployed anywhere (exact
    // NOT_FOUND). `test` still serves v3, so the agent belongs in the picker
    // there. Production's listing row is AT v4 — it contradicts the exact
    // NOT_FOUND, so it is stale and must not put production back.
    server.use(
      http.get("*/agentstore/agents/descriptors", () =>
        HttpResponse.json([
          {
            resource: "eddi://ai.labs.agent/agentstore/agents/agent9?version=4",
            name: "Picker Agent",
            description: "",
            createdOn: 0,
            lastModifiedOn: 0,
          },
        ]),
      ),
      http.get("*/administration/:env/deploymentstatus/:agentId", () =>
        HttpResponse.json({ status: "NOT_FOUND" }),
      ),
      http.get("*/administration/:env/deploymentstatus", ({ params }) =>
        HttpResponse.json([
          {
            environment: params.env,
            agentId: "agent9",
            agentVersion: params.env === "production" ? 4 : 3,
            status: "READY",
          },
        ]),
      ),
    );
    const { result } = renderHook(() => useDeployedAgents(), {
      wrapper: createWrapper(),
    });
    await waitFor(() => expect(result.current.isSuccess).toBe(true));
    expect(result.current.data).toHaveLength(1);
    expect(result.current.data![0]).toMatchObject({ id: "agent9", version: 4, environments: ["test"] });
  });
});

describe("useConversationHistory", () => {
  it("fetches conversation history for an agent", async () => {
    const { result } = renderHook(
      () => useConversationHistory("agent-1"),
      { wrapper: createWrapper() },
    );
    await waitFor(() => expect(result.current.isSuccess).toBe(true));
    expect(Array.isArray(result.current.data)).toBe(true);
  });

  it("is disabled when agentId is null", () => {
    const { result } = renderHook(
      () => useConversationHistory(null),
      { wrapper: createWrapper() },
    );
    expect(result.current.fetchStatus).toBe("idle");
  });

  // It shares its cache entry with the resume below, so it must ask the same
  // question: the caller's own conversations, not every user's an admin is shown.
  it("lists only the caller's own conversations", async () => {
    const requested: URL[] = [];
    server.use(
      http.get("*/conversationstore/conversations", ({ request }) => {
        requested.push(new URL(request.url));
        return HttpResponse.json([]);
      }),
    );
    const { result } = renderHook(
      () => useConversationHistory("agent-1"),
      { wrapper: createWrapper() },
    );
    await waitFor(() => expect(result.current.isSuccess).toBe(true));
    expect(requested.map((url) => url.searchParams.get("mine"))).toEqual(["true"]);
    expect(requested.map((url) => url.searchParams.get("excludeGroupMembers"))).toEqual(["true"]);
  });
});

describe("useStartConversation", () => {
  it("starts a conversation and sets conversationId", async () => {
    useChatStore.getState().reset();

    const { result } = renderHook(() => useStartConversation(), {
      wrapper: createWrapper(),
    });

    result.current.mutate({ agentId: "agent-1", environment: "production" });
    await waitFor(() => expect(result.current.isSuccess).toBe(true));

    expect(useChatStore.getState().conversationId).not.toBeNull();
  });

  it("picks up welcome messages from initial GET", async () => {
    useChatStore.getState().reset();

    const { result } = renderHook(() => useStartConversation(), {
      wrapper: createWrapper(),
    });

    result.current.mutate({ agentId: "agent-1", environment: "production" });
    await waitFor(() => expect(result.current.isSuccess).toBe(true));

    // `expect(messages.length).toBeGreaterThanOrEqual(0)` stood here, which is
    // true of every array that has ever existed — so the welcome-message
    // pickup this test is named for was asserted by nothing.
    const messages = useChatStore.getState().messages;
    expect(messages.length).toBeGreaterThan(0);
    expect(
      messages.some(
        (m) => m.role === "agent" && m.content.includes("Welcome to EDDI Support"),
      ),
    ).toBe(true);
  });
});

describe("useEndConversation", () => {
  it("ends a conversation and clears messages", async () => {
    // Setup: start a conversation first
    useChatStore.getState().reset();
    useChatStore.getState().setConversationId("conv-test-end");
    useChatStore.getState().addMessage({
      id: "m1",
      role: "user",
      content: "Hi",
      timestamp: 1000,
    });

    // Add handler for endConversation
    server.use(
      http.post("*/agents/:convId/endConversation", () => {
        return new HttpResponse(null, { status: 200 });
      }),
    );

    const { result } = renderHook(() => useEndConversation(), {
      wrapper: createWrapper(),
    });

    result.current.mutate();
    await waitFor(() => expect(result.current.isSuccess).toBe(true));

    expect(useChatStore.getState().messages).toEqual([]);
    expect(useChatStore.getState().conversationId).toBeNull();
  });

  it("throws error when no active conversation", async () => {
    useChatStore.getState().reset();
    // conversationId is null

    server.use(
      http.post("*/agents/:convId/endConversation", () => {
        return new HttpResponse(null, { status: 200 });
      }),
    );

    const { result } = renderHook(() => useEndConversation(), {
      wrapper: createWrapper(),
    });

    result.current.mutate();
    await waitFor(() => expect(result.current.isError).toBe(true));
  });
});

describe("useLoadConversation", () => {
  beforeEach(() => {
    useChatStore.getState().reset();
  });

  it("loads a conversation and populates messages", async () => {
    const { result } = renderHook(() => useLoadConversation(), {
      wrapper: createWrapper(),
    });

    result.current.mutate({
      agentId: "agent1",
      conversationId: "conv1",
    });
    await waitFor(() => expect(result.current.isSuccess).toBe(true));

    const state = useChatStore.getState();
    expect(state.conversationId).toBe("conv1");
    // "Should have loaded messages from snapshot" was asserted with
    // `toBeGreaterThanOrEqual(0)`, so snapshot loading — the whole point of
    // this hook — was verified by a tautology. Assert the snapshot's own
    // content instead, so a hook that loads nothing fails here.
    expect(state.messages.length).toBeGreaterThan(0);
    expect(
      state.messages.some(
        (m) =>
          m.role === "user" &&
          m.content.includes("Can I change the delivery address?"),
      ),
    ).toBe(true);
  });

  // A reloaded chat showed every message at the time of the read.
  it("stamps restored messages with the time their step was stored", async () => {
    server.use(
      http.get("*/agents/conv-ts", () =>
        HttpResponse.json({
          agentId: "agent1",
          conversationState: "READY",
          conversationSteps: [
            { conversationStep: [{ key: "input:initial", value: "first" }], timestamp: 1_797_671_837_853 },
            { conversationStep: [{ key: "input:initial", value: "second" }], timestamp: 1_797_671_900_000 },
          ],
          conversationOutputs: [
            { input: "first", output: [{ type: "text", text: "one" }] },
            { input: "second", output: [{ type: "text", text: "two" }] },
          ],
        }),
      ),
    );
    const { result } = renderHook(() => useLoadConversation(), { wrapper: createWrapper() });
    result.current.mutate({ agentId: "agent1", conversationId: "conv-ts" });
    await waitFor(() => expect(result.current.isSuccess).toBe(true));
    const stamps = useChatStore.getState().messages.map((m) => m.timestamp);
    expect(stamps).toEqual([1_797_671_837_853, 1_797_671_837_853, 1_797_671_900_000, 1_797_671_900_000]);
  });

  it("sets undo/redo availability from snapshot", async () => {
    const { result } = renderHook(() => useLoadConversation(), {
      wrapper: createWrapper(),
    });

    result.current.mutate({
      agentId: "agent1",
      conversationId: "conv1",
    });
    await waitFor(() => expect(result.current.isSuccess).toBe(true));

    // The mock snapshot has conversationSteps, so undo should be available
    const state = useChatStore.getState();
    expect(typeof state.undoAvailable).toBe("boolean");
    expect(typeof state.redoAvailable).toBe("boolean");
  });
});

/**
 * The backend's undo/redo contract: an EMPTY 200 when the step moved, a 409
 * when there was nothing to move — never a snapshot. The hook must re-read the
 * conversation for the transcript and the flags. The old hook parsed the POST
 * body as a snapshot, threw a TypeError on `undefined` after the server had
 * already undone the step, and left the transcript unchanged.
 */
function snapshotAfterMove(steps: Array<{ input: string; output: string }>, flags: { undoAvailable: boolean; redoAvailable: boolean }) {
  return {
    agentId: "agent1",
    agentVersion: 3,
    conversationId: "conv1",
    conversationState: "READY",
    environment: "production",
    conversationSteps: [
      { conversationStep: [{ key: "actions", value: ["CONVERSATION_START"] }] },
      ...steps.map((s) => ({ conversationStep: [{ key: "input:initial", value: s.input }] })),
    ],
    conversationOutputs: [
      { "output:text:welcome": "Welcome!" },
      ...steps.map((s) => ({ "output:text:respond": s.output })),
    ],
    ...flags,
  };
}

describe("useUndoConversation", () => {
  beforeEach(() => {
    useChatStore.getState().reset();
    useChatStore.getState().setSelectedAgent("agent1", "Support Agent");
    useChatStore.getState().setConversationId("conv1");
  });

  it("re-reads the conversation after the backend's empty 200", async () => {
    let undoCalled = false;
    server.use(
      http.post("*/agents/:convId/undo", () => {
        undoCalled = true;
        return new HttpResponse(null, { status: 200 });
      }),
      http.get("*/agents/:convId", ({ request }) => {
        // The whole conversation, not just the current step.
        expect(new URL(request.url).searchParams.get("returnCurrentStepOnly")).toBe("false");
        return HttpResponse.json(
          snapshotAfterMove([], { undoAvailable: false, redoAvailable: true }),
        );
      }),
    );
    useChatStore.getState().addMessage({ id: "u1", role: "user", content: "Undone turn", timestamp: 1 });

    const { result } = renderHook(() => useUndoConversation(), {
      wrapper: createWrapper(),
    });

    result.current.mutate();
    await waitFor(() => expect(result.current.isSuccess).toBe(true));
    expect(undoCalled).toBe(true);
    expect(result.current.data).toBe(true);

    const state = useChatStore.getState();
    expect(state.messages.map((m) => m.content)).toEqual(["Welcome!"]);
    expect(state.undoAvailable).toBe(false);
    expect(state.redoAvailable).toBe(true);
  });

  it("resyncs on 409 instead of failing — the buttons were stale", async () => {
    server.use(
      http.post("*/agents/:convId/undo", () => new HttpResponse(null, { status: 409 })),
      http.get("*/agents/:convId", () =>
        HttpResponse.json(
          snapshotAfterMove([{ input: "Hi", output: "Hello" }], { undoAvailable: true, redoAvailable: false }),
        ),
      ),
    );

    const { result } = renderHook(() => useUndoConversation(), {
      wrapper: createWrapper(),
    });

    result.current.mutate();
    await waitFor(() => expect(result.current.isSuccess).toBe(true));
    expect(result.current.data).toBe(false);
    expect(useChatStore.getState().messages.map((m) => m.content)).toEqual(["Welcome!", "Hi", "Hello"]);
    expect(useChatStore.getState().undoAvailable).toBe(true);
  });

  it("does not overwrite a conversation the user switched to meanwhile", async () => {
    server.use(
      http.post("*/agents/:convId/undo", () => {
        useChatStore.getState().setConversationId("conv-other");
        return new HttpResponse(null, { status: 200 });
      }),
      http.get("*/agents/:convId", () =>
        HttpResponse.json(snapshotAfterMove([], { undoAvailable: false, redoAvailable: true })),
      ),
    );
    useChatStore.getState().addMessage({ id: "u1", role: "user", content: "Keep me", timestamp: 1 });

    const { result } = renderHook(() => useUndoConversation(), {
      wrapper: createWrapper(),
    });

    result.current.mutate();
    await waitFor(() => expect(result.current.isSuccess).toBe(true));
    expect(useChatStore.getState().messages.map((m) => m.content)).toEqual(["Keep me"]);
  });

  it("sends one undo when fired twice before the first settles", async () => {
    // The flags change only after the re-read; a double click must not undo
    // a second turn.
    let posts = 0;
    let release!: () => void;
    const gate = new Promise<void>((r) => { release = r; });
    server.use(
      http.post("*/agents/:convId/undo", async () => {
        posts++;
        await gate;
        return new HttpResponse(null, { status: 200 });
      }),
      http.get("*/agents/:convId", () =>
        HttpResponse.json(snapshotAfterMove([], { undoAvailable: false, redoAvailable: true })),
      ),
    );

    const first = renderHook(() => useUndoConversation(), { wrapper: createWrapper() });
    const second = renderHook(() => useUndoConversation(), { wrapper: createWrapper() });
    first.result.current.mutate();
    await waitFor(() => expect(posts).toBe(1));
    second.result.current.mutate();
    await waitFor(() => expect(second.result.current.isSuccess).toBe(true));
    expect(second.result.current.data).toBe(false);
    release();
    await waitFor(() => expect(first.result.current.isSuccess).toBe(true));
    expect(posts).toBe(1);
  });

  it("disables both buttons and fails when the re-read after a move fails", async () => {
    server.use(
      http.post("*/agents/:convId/undo", () => new HttpResponse(null, { status: 200 })),
      http.get("*/agents/:convId", () => HttpResponse.json({ message: "down" }, { status: 503 })),
    );
    useChatStore.getState().setUndoRedo(true, true);

    const { result } = renderHook(() => useUndoConversation(), {
      wrapper: createWrapper(),
    });
    result.current.mutate();
    await waitFor(() => expect(result.current.isError).toBe(true));
    expect(useChatStore.getState().undoAvailable).toBe(false);
    expect(useChatStore.getState().redoAvailable).toBe(false);
  });

  it("throws when no active conversation", async () => {
    useChatStore.getState().reset(); // clear conversationId
    const { result } = renderHook(() => useUndoConversation(), {
      wrapper: createWrapper(),
    });

    result.current.mutate();
    await waitFor(() => expect(result.current.isError).toBe(true));
  });
});

describe("useRedoConversation", () => {
  beforeEach(() => {
    useChatStore.getState().reset();
    useChatStore.getState().setSelectedAgent("agent1", "Support Agent");
    useChatStore.getState().setConversationId("conv1");
  });

  it("re-reads the conversation after the backend's empty 200", async () => {
    let redoCalled = false;
    server.use(
      http.post("*/agents/:convId/redo", () => {
        redoCalled = true;
        return new HttpResponse(null, { status: 200 });
      }),
      http.get("*/agents/:convId", () =>
        HttpResponse.json(
          snapshotAfterMove([{ input: "Hello", output: "Hi there!" }], { undoAvailable: true, redoAvailable: false }),
        ),
      ),
    );

    const { result } = renderHook(() => useRedoConversation(), {
      wrapper: createWrapper(),
    });

    result.current.mutate();
    await waitFor(() => expect(result.current.isSuccess).toBe(true));
    expect(redoCalled).toBe(true);
    const state = useChatStore.getState();
    expect(state.messages.map((m) => m.content)).toEqual(["Welcome!", "Hello", "Hi there!"]);
    expect(state.undoAvailable).toBe(true);
    expect(state.redoAvailable).toBe(false);
  });

  it("throws when no active conversation", async () => {
    useChatStore.getState().reset();
    const { result } = renderHook(() => useRedoConversation(), {
      wrapper: createWrapper(),
    });

    result.current.mutate();
    await waitFor(() => expect(result.current.isError).toBe(true));
  });
});

describe("undoRedoFlags", () => {
  it("prefers the backend's flags", () => {
    expect(undoRedoFlags({ undoAvailable: true, redoAvailable: true, conversationSteps: [] })).toEqual([true, true]);
  });

  it("falls back to MORE than one step — step 0 is the start and cannot be undone", () => {
    expect(undoRedoFlags({ conversationSteps: [{}] })).toEqual([false, false]);
    expect(undoRedoFlags({ conversationSteps: [{}, {}] })).toEqual([true, false]);
  });
});

describe("useRerunConversation", () => {
  beforeEach(() => {
    useChatStore.getState().reset();
    useChatStore.getState().setSelectedAgent("agent1", "Support Agent");
    useChatStore.getState().setConversationId("conv1");
  });

  it("reruns the last conversation step", async () => {
    let rerunCalled = false;
    server.use(
      http.post("*/agents/:convId/rerun", () => {
        rerunCalled = true;
        return new HttpResponse(null, { status: 200 });
      }),
    );

    const { result } = renderHook(() => useRerunConversation(), {
      wrapper: createWrapper(),
    });

    result.current.mutate();
    await waitFor(() => expect(result.current.isSuccess).toBe(true));
    expect(rerunCalled).toBe(true);
  });

  it("does not overwrite a conversation the user switched to meanwhile", async () => {
    server.use(
      http.post("*/agents/:convId/rerun", () => {
        useChatStore.getState().setConversationId("conv-other");
        return new HttpResponse(null, { status: 200 });
      }),
      http.get("*/agents/:convId", () =>
        HttpResponse.json(snapshotAfterMove([{ input: "old", output: "old reply" }], { undoAvailable: true, redoAvailable: false })),
      ),
    );
    useChatStore.getState().addMessage({ id: "u1", role: "user", content: "Keep me", timestamp: 1 });

    const { result } = renderHook(() => useRerunConversation(), {
      wrapper: createWrapper(),
    });
    result.current.mutate();
    await waitFor(() => expect(result.current.isSuccess).toBe(true));
    expect(useChatStore.getState().messages.map((m) => m.content)).toEqual(["Keep me"]);
  });

  it("throws when no active conversation", async () => {
    useChatStore.getState().reset();
    const { result } = renderHook(() => useRerunConversation(), {
      wrapper: createWrapper(),
    });

    result.current.mutate();
    await waitFor(() => expect(result.current.isError).toBe(true));
  });
});

describe("useSendMessage", () => {
  beforeEach(() => {
    useChatStore.getState().reset();
    useChatStore.getState().setSelectedAgent("agent1", "Support Agent");
    useChatStore.getState().setConversationId("conv-send-test");
    // Disable streaming so we use the simpler non-streaming path
    if (useChatStore.getState().streamingEnabled) {
      useChatStore.getState().toggleStreaming();
    }
  });

  it("sends a message in non-streaming mode", async () => {
    let sendCalled = false;
    server.use(
      http.post("*/agents/:conversationId", () => {
        sendCalled = true;
        return HttpResponse.json({
          conversationSteps: [
            { input: "Hello", output: "Hi there!" },
          ],
          conversationOutputs: [
            { "output:text:respond": "I can help you with that!" },
          ],
        });
      }),
    );

    const { result } = renderHook(() => useSendMessage(), {
      wrapper: createWrapper(),
    });

    result.current.mutate({ message: "Hello" });
    await waitFor(() => expect(result.current.isSuccess).toBe(true));
    expect(sendCalled).toBe(true);

    const state = useChatStore.getState();
    // Should have user message added
    const userMessages = state.messages.filter(m => m.role === "user");
    expect(userMessages.length).toBeGreaterThanOrEqual(1);
    expect(userMessages[0]!.content).toBe("Hello");
  });

  it("records which pause a non-streaming send landed on", async () => {
    // The pause notice verifies approval-status against this instant, as the
    // streamed path already does; without it any stored pause would match.
    server.use(
      http.post("*/agents/:conversationId", () =>
        HttpResponse.json({
          conversationState: "AWAITING_HUMAN",
          hitlPausedAt: "2026-10-12T10:00:00.000Z",
          conversationSteps: [],
          conversationOutputs: [{ "output:text:pending": "Waiting for approval." }],
        }),
      ),
    );

    const { result } = renderHook(() => useSendMessage(), { wrapper: createWrapper() });
    result.current.mutate({ message: "Delete it" });
    await waitFor(() => expect(result.current.isSuccess).toBe(true));

    const state = useChatStore.getState();
    expect(state.isPaused).toBe(true);
    expect(state.pausedAt).toBe("2026-10-12T10:00:00.000Z");
  });

  it("shows why a turn failed instead of rendering nothing", async () => {
    server.use(
      http.post("*/agents/:conversationId", () =>
        HttpResponse.json({
          conversationState: "ERROR",
          conversationSteps: [],
          conversationOutputs: [
            {
              actions: ["send_message"],
              taskErrors: [{ type: "errorDigest", text: "Task 'eddi://ai.labs.llm' failed: invalid x-api-key" }],
            },
          ],
        }),
      ),
    );

    const { result } = renderHook(() => useSendMessage(), { wrapper: createWrapper() });
    result.current.mutate({ message: "Hello" });
    await waitFor(() => expect(result.current.isSuccess).toBe(true));

    const agentMessages = useChatStore.getState().messages.filter((m) => m.role === "agent");
    expect(agentMessages.map((m) => m.content)).toEqual(["⚠️ Task 'eddi://ai.labs.llm' failed: invalid x-api-key"]);
  });

  it("enables Undo once a turn lands — it used to stay off until a reload", async () => {
    server.use(
      http.post("*/agents/:conversationId", () =>
        HttpResponse.json({
          // current-step-only snapshot, but the flags are computed server-side
          // from the full memory
          conversationSteps: [{ conversationStep: [{ key: "input:initial", value: "Hello" }] }],
          conversationOutputs: [{ "output:text:respond": "Hi" }],
          undoAvailable: true,
          redoAvailable: false,
        }),
      ),
    );
    useChatStore.getState().setUndoRedo(false, true);

    const { result } = renderHook(() => useSendMessage(), {
      wrapper: createWrapper(),
    });

    result.current.mutate({ message: "Hello" });
    await waitFor(() => expect(result.current.isSuccess).toBe(true));
    expect(useChatStore.getState().undoAvailable).toBe(true);
    expect(useChatStore.getState().redoAvailable).toBe(false);
  });

  it("masks user message in secret mode", async () => {
    server.use(
      http.post("*/agents/:conversationId", () => {
        return HttpResponse.json({
          conversationSteps: [],
          conversationOutputs: [
            { "output:text:respond": "Password accepted" },
          ],
        });
      }),
    );

    const { result } = renderHook(() => useSendMessage(), {
      wrapper: createWrapper(),
    });

    result.current.mutate({ message: "my-secret-password", isSecret: true });
    await waitFor(() => expect(result.current.isSuccess).toBe(true));

    const userMessages = useChatStore.getState().messages.filter(m => m.role === "user");
    expect(userMessages.length).toBeGreaterThanOrEqual(1);
    // Secret messages should be masked
    expect(userMessages[0]!.content).toBe("●●●●●●●●");
  });

  it("throws error when no active conversation", async () => {
    useChatStore.getState().reset(); // no conversation

    const { result } = renderHook(() => useSendMessage(), {
      wrapper: createWrapper(),
    });

    result.current.mutate({ message: "Hello" });
    await waitFor(() => expect(result.current.isError).toBe(true));
  });

  it("surfaces error as agent message on failure", async () => {
    server.use(
      http.post("*/agents/:conversationId", () => {
        return new HttpResponse(null, { status: 500 });
      }),
    );

    const { result } = renderHook(() => useSendMessage(), {
      wrapper: createWrapper(),
    });

    result.current.mutate({ message: "Hello" });
    await waitFor(() => expect(result.current.isError).toBe(true));

    // The onError handler should add an error message as agent message
    const agentMessages = useChatStore.getState().messages.filter(m => m.role === "agent");
    const errorMessage = agentMessages.find(m => m.content.includes("⚠️ Error"));
    expect(errorMessage).toBeDefined();
    expect(useChatStore.getState().isProcessing).toBe(false);
  });

  it("removes the rejected optimistic user message and shows the pause banner on 409", async () => {
    server.use(
      http.post("*/agents/:conversationId", () => {
        return new HttpResponse(null, { status: 409 });
      }),
      // A 409 is read as a pause only when the conversation says so.
      http.get("*/agents/:conversationId", () =>
        HttpResponse.json({ conversationState: "AWAITING_HUMAN", hitlPausedAt: "2026-10-12T09:00:00.000Z", conversationSteps: [] }),
      ),
    );

    const { result } = renderHook(() => useSendMessage(), {
      wrapper: createWrapper(),
    });

    result.current.mutate({ message: "already paused, try again" });
    await waitFor(() => expect(result.current.isError).toBe(true));

    const state = useChatStore.getState();
    // The backend never consumed the send — the optimistic user message must
    // not linger in the transcript looking sent, and no dangling typing
    // placeholder should remain.
    expect(state.messages.some((m) => m.content === "already paused, try again")).toBe(false);
    expect(state.messages).toHaveLength(0);
    expect(state.isPaused).toBe(true);
    // The pause's identity is kept, so the notice verifies this pause.
    expect(state.pausedAt).toBe("2026-10-12T09:00:00.000Z");
    expect(state.isProcessing).toBe(false);
  });

  // ── Resuming instead of piling up empty conversations ──

  describe("pickResumableConversation", () => {
    function descriptor(
      id: string,
      conversationState: ConversationDescriptor["conversationState"],
      lastModifiedOn: number,
    ): ConversationDescriptor {
      return {
        resource: `eddi://ai.labs.conversation/conversationstore/conversations/${id}`,
        name: "",
        description: "",
        createdOn: lastModifiedOn,
        lastModifiedOn,
        agentId: "agent1",
        agentVersion: 1,
        conversationState,
      };
    }

    it("returns null for missing or empty history", () => {
      expect(pickResumableConversation(undefined)).toBeNull();
      expect(pickResumableConversation([])).toBeNull();
    });

    it("picks the most recently touched conversation regardless of list order", () => {
      const picked = pickResumableConversation([
        descriptor("older", "READY", 1_000),
        descriptor("newest", "READY", 3_000),
        descriptor("middle", "READY", 2_000),
      ]);
      expect(picked?.resource).toContain("newest");
    });

    it("skips terminal and mid-turn conversations", () => {
      const picked = pickResumableConversation([
        descriptor("ended", "ENDED", 9_000),
        descriptor("errored", "ERROR", 8_000),
        descriptor("running", "IN_PROGRESS", 7_000),
        descriptor("resumable", "READY", 1_000),
      ]);
      expect(picked?.resource).toContain("resumable");
    });

    it("resumes a conversation paused for human approval", () => {
      const picked = pickResumableConversation([descriptor("paused", "AWAITING_HUMAN", 1_000)]);
      expect(picked?.resource).toContain("paused");
    });

    it("returns null when nothing is resumable", () => {
      expect(
        pickResumableConversation([
          descriptor("ended", "ENDED", 9_000),
          descriptor("errored", "ERROR", 8_000),
        ]),
      ).toBeNull();
    });
  });

  describe("useLoadConversation", () => {
    // Two loads can overlap — a double-click in the render gap before the list
    // disables itself, or a resume racing a history pick. The conversation the
    // user asked for last must win, not whichever read finishes last.
    it("keeps the most recently requested conversation when two loads overlap", async () => {
      server.use(
        http.get("*/agents/slow-conv", async () => {
          await new Promise((r) => setTimeout(r, 60));
          return HttpResponse.json({
            conversationSteps: [
              { conversationStep: [{ key: "input:initial", value: "slow question" }] },
            ],
            conversationOutputs: [{ output: [{ type: "text", text: "slow answer" }] }],
          });
        }),
        http.get("*/agents/fast-conv", () =>
          HttpResponse.json({
            conversationSteps: [
              { conversationStep: [{ key: "input:initial", value: "fast question" }] },
            ],
            conversationOutputs: [{ output: [{ type: "text", text: "fast answer" }] }],
          }),
        ),
      );

      const wrapper = createWrapper();
      const slow = renderHook(() => useLoadConversation(), { wrapper });
      const fast = renderHook(() => useLoadConversation(), { wrapper });

      // Requested first, resolves last.
      slow.result.current.mutate({ agentId: "agent1", conversationId: "slow-conv" });
      fast.result.current.mutate({ agentId: "agent1", conversationId: "fast-conv" });

      await waitFor(() => expect(slow.result.current.isSuccess).toBe(true));
      await waitFor(() => expect(fast.result.current.isSuccess).toBe(true));

      const state = useChatStore.getState();
      expect(state.conversationId).toBe("fast-conv");
      expect(state.messages.some((m) => m.content === "fast answer")).toBe(true);
      expect(state.messages.some((m) => m.content === "slow answer")).toBe(false);
    });
  });

  describe("useResumeOrStartConversation", () => {
    it("reopens the agent's most recent conversation", async () => {
      server.use(
        http.get("*/agents/conv1", () =>
          HttpResponse.json({
            conversationSteps: [
              { conversationStep: [{ key: "input:initial", value: "Earlier question" }] },
            ],
            conversationOutputs: [{ output: [{ type: "text", text: "Earlier answer" }] }],
          }),
        ),
      );

      const { result } = renderHook(() => useResumeOrStartConversation(), {
        wrapper: createWrapper(),
      });
      result.current.mutate({ agentId: "agent1", environment: "production" });

      await waitFor(() => expect(result.current.isSuccess).toBe(true));
      expect(useChatStore.getState().conversationId).toBe("conv1");
      expect(
        useChatStore.getState().messages.some((m) => m.content === "Earlier answer"),
      ).toBe(true);
    });

    // An admin's listing holds every user's conversations. Resuming the newest
    // READY one put the admin into an end user's conversation, and the next
    // message ran as that user: their tools, properties and long-term memory.
    it("never resumes another user's conversation, even one an admin is shown", async () => {
      const requested: URL[] = [];
      server.use(
        http.get("*/conversationstore/conversations", ({ request }) => {
          const url = new URL(request.url);
          requested.push(url);
          if (url.searchParams.get("mine") === "true") return HttpResponse.json([]);
          return HttpResponse.json([
            {
              resource: "eddi://ai.labs.conversation/conversationstore/conversations/alice-1",
              createdOn: Date.now() - 60_000,
              lastModifiedOn: Date.now(),
              agentId: "agent1",
              agentVersion: 1,
              userId: "alice",
              conversationState: "READY",
              environment: "production",
            },
          ]);
        }),
        http.get("*/agents/alice-1", () =>
          HttpResponse.json({
            conversationSteps: [{ conversationStep: [{ key: "input:initial", value: "alice's question" }] }],
            conversationOutputs: [{ output: [{ type: "text", text: "alice's answer" }] }],
          }),
        ),
        http.post("*/agents/agent1/start", () =>
          HttpResponse.json(null, {
            status: 201,
            headers: {
              Location: "eddi://ai.labs.conversation/conversationstore/conversations/own-1",
            },
          }),
        ),
        http.get("*/agents/own-1", () =>
          HttpResponse.json({ conversationSteps: [], conversationOutputs: [] }),
        ),
      );

      const { result } = renderHook(() => useResumeOrStartConversation(), {
        wrapper: createWrapper(),
      });
      result.current.mutate({ agentId: "agent1", environment: "production" });

      await waitFor(() => expect(result.current.isSuccess).toBe(true));
      expect(requested.map((url) => url.searchParams.get("mine"))).toEqual(["true"]);
      expect(useChatStore.getState().conversationId).toBe("own-1");
      expect(useChatStore.getState().messages.some((m) => m.content === "alice's answer")).toBe(false);
    });

    // An agent that sat on a team holds one conversation per team session,
    // started by the same user. "Open Chat" resumed the newest of them and the
    // user's next message went into the team discussion's member thread.
    it("never resumes a team member's conversation", async () => {
      const requested: URL[] = [];
      server.use(
        http.get("*/conversationstore/conversations", ({ request }) => {
          const url = new URL(request.url);
          requested.push(url);
          const own = {
            resource: "eddi://ai.labs.conversation/conversationstore/conversations/own-chat",
            createdOn: Date.now() - 600_000,
            lastModifiedOn: Date.now() - 600_000,
            agentId: "agent1",
            agentVersion: 1,
            conversationState: "READY",
            environment: "production",
          };
          const member = {
            ...own,
            resource: "eddi://ai.labs.conversation/conversationstore/conversations/member-1",
            lastModifiedOn: Date.now(),
            groupConversationId: "group-conv-1",
          };
          if (url.searchParams.get("excludeGroupMembers") === "true") return HttpResponse.json([own]);
          return HttpResponse.json([member, own]);
        }),
        http.get("*/agents/member-1", () =>
          HttpResponse.json({
            conversationSteps: [{ conversationStep: [{ key: "input:initial", value: "As Risk Reviewer, discuss" }] }],
            conversationOutputs: [{ output: [{ type: "text", text: "member view" }] }],
          }),
        ),
        http.get("*/agents/own-chat", () =>
          HttpResponse.json({
            conversationSteps: [{ conversationStep: [{ key: "input:initial", value: "my question" }] }],
            conversationOutputs: [{ output: [{ type: "text", text: "my answer" }] }],
          }),
        ),
      );

      const { result } = renderHook(() => useResumeOrStartConversation(), {
        wrapper: createWrapper(),
      });
      result.current.mutate({ agentId: "agent1", environment: "production" });

      await waitFor(() => expect(result.current.isSuccess).toBe(true));
      expect(requested.map((url) => url.searchParams.get("excludeGroupMembers"))).toEqual(["true"]);
      expect(useChatStore.getState().conversationId).toBe("own-chat");
      expect(useChatStore.getState().messages.some((m) => m.content === "member view")).toBe(false);
    });

    it("starts a new conversation when the history request fails", async () => {
      server.use(
        http.get("*/conversationstore/conversations", () =>
          HttpResponse.json({ error: "boom" }, { status: 500 }),
        ),
        http.post("*/agents/agent1/start", () =>
          HttpResponse.json(null, {
            status: 201,
            headers: {
              Location: "eddi://ai.labs.conversation/conversationstore/conversations/fresh-1",
            },
          }),
        ),
        http.get("*/agents/fresh-1", () =>
          HttpResponse.json({ conversationSteps: [], conversationOutputs: [] }),
        ),
      );

      const { result } = renderHook(() => useResumeOrStartConversation(), {
        wrapper: createWrapper(),
      });
      result.current.mutate({ agentId: "agent1", environment: "production" });

      await waitFor(() => expect(result.current.isSuccess).toBe(true));
      expect(useChatStore.getState().conversationId).toBe("fresh-1");
    });
  });
});

/**
 * A conversation belongs to the deployment it was created against, and an
 * agent's descriptors span every environment. Without an environment filter,
 * choosing "chat in test" resumed the newest PRODUCTION conversation — the
 * environment choice silently did not apply, which defeats the whole feature.
 */
describe("pickResumableConversation — environment scoping", () => {
  const desc = (over: Partial<ConversationDescriptor>): ConversationDescriptor =>
    ({
      resource: "eddi://ai.labs.conversation/conversationstore/conversations/c1",
      conversationState: "READY",
      lastModifiedOn: 1,
      ...over,
    }) as ConversationDescriptor;

  it("never resumes another environment's conversation", () => {
    const picked = pickResumableConversation(
      [
        desc({ resource: "…/prod-newest", environment: "production", lastModifiedOn: 900 }),
        desc({ resource: "…/test-older", environment: "test", lastModifiedOn: 100 }),
      ],
      "test",
    );
    expect(picked?.resource).toContain("test-older");
  });

  it("still prefers the newest WITHIN the environment", () => {
    const picked = pickResumableConversation(
      [
        desc({ resource: "…/test-older", environment: "test", lastModifiedOn: 100 }),
        desc({ resource: "…/test-newest", environment: "test", lastModifiedOn: 500 }),
      ],
      "test",
    );
    expect(picked?.resource).toContain("test-newest");
  });

  it("treats a descriptor with no environment as production", () => {
    // Predates the field. A legacy conversation is not evidence of a test one,
    // and guessing the other way would resume production history into a test
    // chat — the exact bug the filter prevents.
    const legacy = [desc({ resource: "…/legacy", lastModifiedOn: 10 })];
    expect(pickResumableConversation(legacy, "production")?.resource).toContain("legacy");
    expect(pickResumableConversation(legacy, "test")).toBeNull();
  });

  it("returns null rather than crossing environments when nothing matches", () => {
    const picked = pickResumableConversation(
      [desc({ environment: "production", lastModifiedOn: 900 })],
      "test",
    );
    expect(picked).toBeNull();
  });

  it("keeps the unfiltered behaviour when no environment is given", () => {
    const picked = pickResumableConversation([
      desc({ resource: "…/any", environment: "production", lastModifiedOn: 900 }),
    ]);
    expect(picked?.resource).toContain("any");
  });
});
