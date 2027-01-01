import { describe, it, expect, beforeEach, beforeAll, vi } from "vitest";
import { act, screen, waitFor, fireEvent } from "@testing-library/react";
import { renderWithProviders, userEvent } from "@eddi/app-kit/test/test-utils";
import { ChatPanel } from "@eddi/app-kit/components/chat/chat-panel";
import { useChatStore } from "@eddi/app-kit/hooks/use-chat";
import { useDebugStore } from "@eddi/app-kit/hooks/use-debug-events";
import { server } from "@eddi/app-kit/test/mocks/server";
import { http, HttpResponse } from "msw";

describe("ChatPanel", () => {
  const mockWriteText = vi.fn();

  beforeAll(() => {
    window.HTMLElement.prototype.scrollIntoView = vi.fn();
    
    if (typeof navigator !== "undefined") {
      if (!navigator.clipboard) {
        Object.defineProperty(navigator, "clipboard", {
          value: { writeText: mockWriteText },
          writable: true,
          configurable: true,
        });
      } else {
        vi.spyOn(navigator.clipboard, "writeText").mockImplementation(mockWriteText);
      }
    }
  });

  beforeEach(() => {
    useChatStore.getState().reset();
    useChatStore.setState({ streamingEnabled: false });
    useDebugStore.getState().reset();
    mockWriteText.mockReset();
  });

  it("renders empty state initially when no agent is selected", () => {
    renderWithProviders(<ChatPanel />);
    expect(screen.getByText("Select an agent and start chatting!")).toBeInTheDocument();
  });

  /** Handlers every agent-selection test needs: one deployed agent to pick. */
  function useDeployedAgent1() {
    server.use(
      http.get("*/agentstore/agents/descriptors", () => {
        return HttpResponse.json([
          {
            resource: "eddi://ai.labs.agent/agentstore/agents/agent1?version=1",
            name: "Customer Support Bot",
            description: "Answers user questions",
          },
        ]);
      }),
      http.get("*/documentdescriptor/descriptors/agentstore/agents/agent1", () => {
        return HttpResponse.json({
          resource: "eddi://ai.labs.agent/agentstore/agents/agent1?version=1",
          name: "Customer Support Bot",
          description: "Answers user questions",
        });
      }),
      http.get("*/deployment/production/agentstore/agents/agent1/version/1", () => {
        return HttpResponse.json({ status: "READY" });
      }),
    );
  }

  async function selectCustomerSupportBot() {
    const user = userEvent.setup();
    renderWithProviders(<ChatPanel />);

    const selector = screen.getByTestId("agent-selector");
    expect(selector).toBeInTheDocument();

    await user.click(selector);
    const option = await screen.findByText("Customer Support Bot");
    await user.click(option);
  }

  // Picking an agent reopens where the user left off. Starting a fresh
  // conversation on every open used to litter history with empty entries and
  // silently drop the thread the user was in.
  it("selecting an agent reopens its most recent conversation", async () => {
    useDeployedAgent1();
    let started = false;
    server.use(
      http.post("*/agents/agent1/start", () => {
        started = true;
        return HttpResponse.json(null, {
          status: 201,
          headers: {
            Location: "eddi://ai.labs.conversation/conversationstore/conversations/conv123",
          },
        });
      }),
      // conv1 is the mock's most recent READY conversation for agent1.
      http.get("*/agents/conv1", () => {
        return HttpResponse.json({
          conversationSteps: [{ conversationStep: [{ key: "input:initial", value: "Earlier question" }] }],
          conversationOutputs: [{ output: [{ type: "text", text: "Earlier answer" }] }],
        });
      }),
    );

    await selectCustomerSupportBot();

    await waitFor(() => {
      expect(useChatStore.getState().selectedAgentId).toBe("agent1");
      expect(useChatStore.getState().conversationId).toBe("conv1");
    });
    expect(await screen.findByText("Earlier answer")).toBeInTheDocument();
    expect(started).toBe(false);
  });

  it("selecting an agent with nothing resumable starts a new conversation", async () => {
    useDeployedAgent1();
    server.use(
      // No conversation history for this agent at all.
      http.get("*/conversationstore/conversations", () => HttpResponse.json([])),
      http.post("*/agents/agent1/start", () => {
        return HttpResponse.json(null, {
          status: 201,
          headers: {
            Location: "eddi://ai.labs.conversation/conversationstore/conversations/conv123",
          },
        });
      }),
      http.get("*/agents/conv123", () => {
        return HttpResponse.json({
          conversationSteps: [],
          conversationOutputs: [{ output: [{ type: "text", text: "Welcome to support!" }] }],
        });
      }),
    );

    await selectCustomerSupportBot();

    await waitFor(() => {
      expect(useChatStore.getState().selectedAgentId).toBe("agent1");
      expect(useChatStore.getState().conversationId).toBe("conv123");
      expect(screen.getByText("Welcome to support!")).toBeInTheDocument();
    });
  });

  it("falls back to a new conversation when the resumable one cannot be read", async () => {
    useDeployedAgent1();
    server.use(
      http.get("*/agents/conv1", () => HttpResponse.json({ error: "gone" }, { status: 404 })),
      http.post("*/agents/agent1/start", () => {
        return HttpResponse.json(null, {
          status: 201,
          headers: {
            Location: "eddi://ai.labs.conversation/conversationstore/conversations/conv123",
          },
        });
      }),
      http.get("*/agents/conv123", () => {
        return HttpResponse.json({
          conversationSteps: [],
          conversationOutputs: [{ output: [{ type: "text", text: "Welcome to support!" }] }],
        });
      }),
    );

    await selectCustomerSupportBot();

    await waitFor(() => {
      expect(useChatStore.getState().conversationId).toBe("conv123");
    });
  });

  /**
   * The restart control on the Manager's main 1:1 agent chat.
   *
   * It has always been here and has always worked — but nothing asserted it,
   * while the drawer's equivalent (`drawer-new-conversation`) and the history
   * panel's (`new-conversation-btn`) both had coverage. A control that exists
   * and quietly does nothing is a real failure mode on this page: the group
   * page's "New Discussion" was exactly that for months, because an effect put
   * back the state the handler had just cleared.
   */
  describe("New Conversation", () => {
    it("offers restart and end once a conversation is open", () => {
      useChatStore.getState().setSelectedAgent("agent1", "Test Agent");
      useChatStore.getState().setConversationId("conv1");

      renderWithProviders(<ChatPanel />);

      expect(screen.getByTestId("new-conversation")).toBeInTheDocument();
      expect(screen.getByTestId("end-conversation")).toBeInTheDocument();
    });

    it("offers neither before a conversation exists", () => {
      useChatStore.getState().setSelectedAgent("agent1", "Test Agent");

      renderWithProviders(<ChatPanel />);

      // Nothing to restart or end yet — the gate is deliberate, not an oversight.
      expect(screen.queryByTestId("new-conversation")).not.toBeInTheDocument();
      expect(screen.queryByTestId("end-conversation")).not.toBeInTheDocument();
    });

    it("starts a fresh conversation and clears the transcript", async () => {
      const user = userEvent.setup();
      let started = 0;
      server.use(
        http.post("*/agents/agent1/start", () => {
          started += 1;
          return HttpResponse.json(null, {
            status: 201,
            headers: {
              Location:
                "eddi://ai.labs.conversation/conversationstore/conversations/conv-fresh",
            },
          });
        }),
        http.get("*/agents/conv-fresh", () =>
          HttpResponse.json({ conversationSteps: [], conversationOutputs: [] }),
        ),
      );

      useChatStore.getState().setSelectedAgent("agent1", "Test Agent");
      useChatStore.getState().setConversationId("conv1");
      useChatStore.getState().addMessage({
        id: "m1",
        role: "agent",
        content: "Something from the conversation being left behind",
        timestamp: Date.now(),
      });

      renderWithProviders(<ChatPanel />);
      expect(
        screen.getByText("Something from the conversation being left behind"),
      ).toBeInTheDocument();

      await user.click(screen.getByTestId("new-conversation"));

      await waitFor(() => {
        expect(useChatStore.getState().conversationId).toBe("conv-fresh");
      });
      expect(started).toBe(1);
      expect(
        screen.queryByText("Something from the conversation being left behind"),
      ).not.toBeInTheDocument();
    });
  });

  it("supports sending a normal text message and quick replies", async () => {
    const user = userEvent.setup();
    
    useChatStore.getState().setSelectedAgent("agent1", "Test Agent");
    useChatStore.getState().setConversationId("conv1");
    useChatStore.getState().setQuickReplies(["Yes", "No"]);

    server.use(
      http.post("*/agents/conv1", () => {
        return HttpResponse.json({
          conversationOutputs: [
            {
              output: [{ type: "text", text: "I processed your request" }],
              quickReplies: ["Yes", "No"],
            },
          ],
        });
      })
    );

    renderWithProviders(<ChatPanel />);

    const input = screen.getByTestId("chat-input");
    const sendBtn = screen.getByTestId("chat-send");
    expect(sendBtn).toBeInTheDocument();
    // Sends open once the agent's review lookup has answered.
    await waitFor(() => expect(input).toBeEnabled());

    await user.type(input, "Hello bot");
    await user.click(sendBtn);

    await waitFor(() => {
      expect(screen.getByText("I processed your request")).toBeInTheDocument();
    });

    // Quick reply click
    const qrBtns = screen.getAllByTestId("quick-reply-btn");
    expect(qrBtns[0]).toHaveTextContent("Yes");
    await user.click(qrBtns[0]!);

    await waitFor(() => {
      const messages = useChatStore.getState().messages;
      expect(messages.some((m) => m.role === "user" && m.content === "Yes")).toBe(true);
    });
  });

  it("holds every send until the agent's review notice has had its chance to appear", async () => {
    // The notice loads on its own; sending was open as soon as a conversation
    // existed, so a turn could be committed before the person was told it may be read.
    let answer: () => void = () => {};
    const answered = new Promise<void>((resolve) => { answer = resolve; });
    server.use(
      http.get("*/agents/:agentId/profile", async () => {
        await answered;
        return HttpResponse.json({ agentId: "agent1", reviewNotice: "The team may read this chat." });
      })
    );
    useChatStore.getState().setSelectedAgent("agent1", "Test Agent");
    useChatStore.getState().setConversationId("conv1");
    useChatStore.getState().setQuickReplies(["Yes"]);

    renderWithProviders(<ChatPanel />);

    expect(screen.getByTestId("chat-input")).toBeDisabled();
    expect(screen.queryByTestId("quick-reply-btn")).not.toBeInTheDocument();

    answer();

    expect(await screen.findByTestId("chat-review-notice")).toHaveTextContent("The team may read this chat.");
    await waitFor(() => expect(screen.getByTestId("chat-input")).not.toBeDisabled());
    expect(screen.getByTestId("quick-reply-btn")).toBeInTheDocument();
  });

  // "Name the chat shows" (appearance.displayName) reached Home and the catalog
  // but no chat: the header and the screen reader named the internal agent name.
  it("shows the agent's display name and accent, keeping the internal name in the store", async () => {
    server.use(
      http.get("*/agents/:agentId/profile", () =>
        HttpResponse.json({
          agentId: "agent1",
          appearance: { displayName: "Ava", accentColor: "#0a7d55", starters: [] },
        }),
      ),
    );
    useChatStore.getState().setSelectedAgent("agent1", "support-bot-v3");
    useChatStore.getState().setConversationId("conv1");

    renderWithProviders(<ChatPanel />);

    const name = await screen.findByTestId("agent-selector-name");
    await waitFor(() => expect(name).toHaveTextContent("Ava"));
    expect(name).toHaveAttribute("title", "support-bot-v3");
    expect(screen.getByTestId("agent-selector-icon")).toHaveStyle({ color: "#0a7d55" });
    expect(useChatStore.getState().selectedAgentName).toBe("support-bot-v3");

    // A reply arriving now is announced under the display name.
    act(() => {
      useChatStore.getState().addMessage({ id: "r1", role: "agent", content: "Hello", timestamp: 1 });
    });
    await waitFor(() => expect(screen.getByTestId("reply-announcer")).toHaveTextContent("Ava said: Hello"));
  });

  it("toggles secret mode and sends a masked input", async () => {
    const user = userEvent.setup();
    
    useChatStore.getState().setSelectedAgent("agent1", "Test Agent");
    useChatStore.getState().setConversationId("conv1");

    server.use(
      http.post("*/agents/conv1", () => {
        return HttpResponse.json({
          conversationOutputs: [
            {
              output: [{ type: "text", text: "Secret verified" }],
            },
          ],
        });
      })
    );

    renderWithProviders(<ChatPanel />);

    const toggle = screen.getByTestId("chat-secret-toggle");
    await user.click(toggle);

    // Now input is password type
    const input = screen.getByTestId("chat-input");
    expect(input).toHaveAttribute("type", "password");

    await user.type(input, "my-secret-key");
    const sendBtn = screen.getByTestId("chat-send");
    await user.click(sendBtn);

    // User message shown in chat should be masked
    expect(await screen.findByText("●●●●●●●●")).toBeInTheDocument();
  });

  /** T2.5 — one composer mode at a time, and a secret never echoed into the textarea. */
  it("switching secret mode off drops the secret and brings back the text draft", async () => {
    const user = userEvent.setup();
    useChatStore.getState().setSelectedAgent("agent1", "Test Agent");
    useChatStore.getState().setConversationId("conv1");
    renderWithProviders(<ChatPanel />);
    // The composer opens once the agent's review notice has had its chance.
    await waitFor(() => expect(screen.getByTestId("chat-input")).not.toBeDisabled());

    await user.type(screen.getByTestId("chat-input"), "plain draft");
    expect(screen.getByTestId("chat-input")).toHaveValue("plain draft");
    await user.click(screen.getByTestId("chat-secret-toggle"));
    expect(screen.getByTestId("chat-input")).toHaveAttribute("type", "password");
    expect(screen.getByTestId("chat-input")).toHaveValue("");
    await user.type(screen.getByTestId("chat-input"), "hunter2");

    await user.click(screen.getByTestId("chat-secret-toggle"));
    expect(screen.getByTestId("chat-input").tagName).toBe("TEXTAREA");
    expect(screen.getByTestId("chat-input")).toHaveValue("plain draft");
    expect(document.body.textContent).not.toContain("hunter2");

    await user.click(screen.getByTestId("chat-secret-toggle"));
    expect(screen.getByTestId("chat-input")).toHaveValue("");
  });

  it("hides quick replies while secret mode is on", async () => {
    const user = userEvent.setup();
    useChatStore.getState().setSelectedAgent("agent1", "Test Agent");
    useChatStore.getState().setConversationId("conv1");
    useChatStore.getState().setQuickReplies(["Skip"]);
    renderWithProviders(<ChatPanel />);

    expect(await screen.findByTestId("quick-reply-btn")).toBeInTheDocument();
    await user.click(screen.getByTestId("chat-secret-toggle"));
    expect(screen.queryByTestId("quick-reply-btn")).toBeNull();
    await user.click(screen.getByTestId("chat-secret-toggle"));
    expect(screen.getByTestId("quick-reply-btn")).toBeInTheDocument();
  });

  it("sends an e-mail field the agent asked for as an ordinary turn, and lets the user type instead", async () => {
    const user = userEvent.setup();
    const bodies: string[] = [];
    useChatStore.getState().setSelectedAgent("agent1", "Test Agent");
    useChatStore.getState().setConversationId("conv1");
    useChatStore.getState().setInputField({ subType: "email", label: "Your e-mail" });
    server.use(
      http.post("*/agents/conv1", async ({ request }) => {
        // A plain turn goes out as the text itself; one with context (a
        // secret's `secretInput`) as JSON.
        bodies.push(await request.text());
        return HttpResponse.json({ conversationOutputs: [{ output: [{ type: "text", text: "Thanks" }] }] });
      }),
    );
    renderWithProviders(<ChatPanel />);

    const field = screen.getByLabelText("Your e-mail");
    expect(field).toHaveAttribute("type", "email");
    await waitFor(() => expect(field).not.toBeDisabled());
    await user.type(field, "me@example.com{Enter}");
    await waitFor(() => expect(bodies).toHaveLength(1));
    expect(bodies[0]).toContain("me@example.com");
    expect(bodies[0]).not.toContain("secretInput");
    expect(await screen.findByText("me@example.com")).toBeInTheDocument();

    useChatStore.getState().setInputField({ subType: "password", label: "API key" });
    await user.click(await screen.findByTestId("secret-input-cancel"));
    expect(screen.queryByTestId("secret-input-field")).toBeNull();
    expect(screen.getByTestId("chat-input").tagName).toBe("TEXTAREA");
  });

  it("dropping a file on the chat area stages it as an attachment", async () => {
    useChatStore.getState().setSelectedAgent("agent1", "Test Agent");
    useChatStore.getState().setConversationId("conv1");
    server.use(
      http.post("*/conversations/conv1/attachments", () =>
        HttpResponse.json(
          { storageRef: "drop-ref-1", fileName: "dropped.txt", mimeType: "text/plain", sizeBytes: 3, forwardableInline: true },
          { status: 201 },
        ),
      ),
    );
    renderWithProviders(<ChatPanel />);

    const zone = screen.getByTestId("chat-input").closest(".relative")!;
    const dataTransfer = {
      files: [new File(["abc"], "dropped.txt", { type: "text/plain" })],
      types: ["Files"],
    };
    fireEvent.dragEnter(zone, { dataTransfer });
    expect(screen.getByTestId("file-drop-overlay")).toBeInTheDocument();
    fireEvent.drop(zone, { dataTransfer });

    expect(await screen.findByTestId("attachment-chip")).toBeInTheDocument();
    expect(screen.queryByTestId("file-drop-overlay")).not.toBeInTheDocument();
  });

  it("blocks attachments in secret mode — disables attach, drops staged files, never forwards", async () => {
    const user = userEvent.setup();
    useChatStore.getState().setSelectedAgent("agent1", "Test Agent");
    useChatStore.getState().setConversationId("conv1");

    let sentBody:
      | { input?: string; context?: Record<string, { value?: { storageRef?: string } }> }
      | null = null;
    let deleteCalled = false;
    server.use(
      http.post("*/conversations/conv1/attachments", () =>
        HttpResponse.json(
          { storageRef: "ref-secret", fileName: "secret.txt", mimeType: "text/plain", sizeBytes: 3, forwardableInline: true },
          { status: 201 },
        ),
      ),
      http.delete("*/conversations/conv1/attachments/:storageRef", () => {
        deleteCalled = true;
        return HttpResponse.json({ deleted: true });
      }),
      http.post("*/agents/conv1", async ({ request }) => {
        sentBody = (await request.json()) as typeof sentBody;
        return HttpResponse.json({ conversationOutputs: [] });
      }),
    );

    renderWithProviders(<ChatPanel />);

    // Stage a file and wait for the upload to settle (remove button only shows
    // once status leaves "uploading"), then flip secret mode on.
    await user.upload(
      screen.getByTestId("chat-file-input"),
      new File(["abc"], "secret.txt", { type: "text/plain" }),
    );
    await screen.findByTestId("attachment-remove");
    await user.click(screen.getByTestId("chat-secret-toggle"));

    // Attach is disabled and the staged chip is dropped (its blob deleted).
    expect(screen.getByTestId("chat-attach-btn")).toBeDisabled();
    await waitFor(() =>
      expect(screen.queryByTestId("attachment-chip")).not.toBeInTheDocument(),
    );
    await waitFor(() => expect(deleteCalled).toBe(true));

    // Send the masked secret — no attachment_* context, no chip in the bubble.
    await user.type(screen.getByTestId("chat-input"), "my-secret");
    await user.click(screen.getByTestId("chat-send"));

    expect(await screen.findByText("●●●●●●●●")).toBeInTheDocument();
    // The secret turn is sent with the secret flag but NO attachment_* context.
    await waitFor(() => {
      expect(sentBody?.context?.secretInput).toBeTruthy();
      expect(sentBody?.context?.attachment_0).toBeUndefined();
    });
    expect(screen.queryByTestId("message-attachments")).not.toBeInTheDocument();
  });

  it("uploads a picked file as a pending attachment, not an inline text message", async () => {
    const user = userEvent.setup();
    useChatStore.getState().setSelectedAgent("agent1", "Test Agent");
    useChatStore.getState().setConversationId("conv1");

    server.use(
      http.post("*/conversations/conv1/attachments", () =>
        HttpResponse.json(
          {
            storageRef: "attachments-ref-123",
            fileName: "test-file.txt",
            mimeType: "text/plain",
            sizeBytes: 13,
            forwardableInline: true,
          },
          { status: 201 },
        ),
      ),
    );

    renderWithProviders(<ChatPanel />);

    const fileInput = screen.getByTestId("chat-file-input");
    const file = new File(["dummy content"], "test-file.txt", { type: "text/plain" });
    await user.upload(fileInput, file);

    // A pending chip appears — the file is NOT sent as inline "[ref:...]" text.
    expect(await screen.findByTestId("attachment-chip")).toBeInTheDocument();
    // Uploading must add NO chat message at all (regression guard: it used to
    // push "📎 file [ref:...]" as inline text the backend never parsed). The
    // chip lives in local component state, not the conversation.
    expect(useChatStore.getState().messages).toHaveLength(0);
  });

  it("forwards an uploaded attachment as attachment_* context when sent", async () => {
    const user = userEvent.setup();
    useChatStore.getState().setSelectedAgent("agent1", "Test Agent");
    useChatStore.getState().setConversationId("conv1");

    let sentBody:
      | { input?: string; context?: Record<string, { value?: { storageRef?: string } }> }
      | null = null;

    server.use(
      http.post("*/conversations/conv1/attachments", () =>
        HttpResponse.json(
          {
            storageRef: "attachments-ref-123",
            fileName: "test-file.txt",
            mimeType: "text/plain",
            sizeBytes: 13,
            forwardableInline: true,
          },
          { status: 201 },
        ),
      ),
      http.post("*/agents/conv1", async ({ request }) => {
        sentBody = (await request.json()) as typeof sentBody;
        return HttpResponse.json({ conversationOutputs: [] });
      }),
    );

    renderWithProviders(<ChatPanel />);

    const fileInput = screen.getByTestId("chat-file-input");
    const file = new File(["dummy content"], "test-file.txt", { type: "text/plain" });
    await user.upload(fileInput, file);
    await screen.findByTestId("attachment-chip");

    await user.type(screen.getByTestId("chat-input"), "look at this");
    await user.click(screen.getByTestId("chat-send"));

    await waitFor(() => {
      expect(sentBody?.context?.attachment_0?.value?.storageRef).toBe("attachments-ref-123");
    });
    // The user bubble renders the sent attachment.
    expect(await screen.findByTestId("message-attachments")).toBeInTheDocument();
  });

  it("allows an attachment-only turn (empty text) and forwards it as context", async () => {
    const user = userEvent.setup();
    useChatStore.getState().setSelectedAgent("agent1", "Test Agent");
    useChatStore.getState().setConversationId("conv1");

    let sentBody:
      | { input?: string; context?: Record<string, { value?: { storageRef?: string } }> }
      | null = null;
    server.use(
      http.post("*/conversations/conv1/attachments", () =>
        HttpResponse.json(
          { storageRef: "ref-only", fileName: "a.txt", mimeType: "text/plain", sizeBytes: 5, forwardableInline: true },
          { status: 201 },
        ),
      ),
      http.post("*/agents/conv1", async ({ request }) => {
        sentBody = (await request.json()) as typeof sentBody;
        return HttpResponse.json({ conversationOutputs: [] });
      }),
    );

    renderWithProviders(<ChatPanel />);
    await user.upload(screen.getByTestId("chat-file-input"), new File(["hello"], "a.txt", { type: "text/plain" }));
    await screen.findByTestId("attachment-chip");

    // No text typed — send is enabled purely by the ready attachment.
    await user.click(screen.getByTestId("chat-send"));

    await waitFor(() => {
      expect(sentBody?.context?.attachment_0?.value?.storageRef).toBe("ref-only");
      expect(sentBody?.input).toBe("");
    });
  });

  it("shows an error chip when an upload is rejected", async () => {
    const user = userEvent.setup();
    useChatStore.getState().setSelectedAgent("agent1", "Test Agent");
    useChatStore.getState().setConversationId("conv1");

    server.use(
      http.post("*/conversations/conv1/attachments", () =>
        HttpResponse.json({ error: "MIME type not allowed", code: "ATTACHMENT_REJECTED" }, { status: 400 }),
      ),
    );

    renderWithProviders(<ChatPanel />);
    await user.upload(screen.getByTestId("chat-file-input"), new File(["x"], "bad.exe", { type: "text/plain" }));

    expect(await screen.findByText("bad.exe was rejected — MIME type not allowed")).toBeInTheDocument();
  });

  it("enforces the per-turn attachment cap in the UI", async () => {
    const user = userEvent.setup();
    useChatStore.getState().setSelectedAgent("agent1", "Test Agent");
    useChatStore.getState().setConversationId("conv1");

    server.use(
      http.post("*/conversations/conv1/attachments", () =>
        HttpResponse.json(
          { storageRef: `ref-${Math.random()}`, fileName: "f.txt", mimeType: "text/plain", sizeBytes: 1, forwardableInline: true },
          { status: 201 },
        ),
      ),
    );

    renderWithProviders(<ChatPanel />);
    const files = Array.from({ length: 6 }, (_, i) => new File(["x"], `f${i}.txt`, { type: "text/plain" }));
    await user.upload(screen.getByTestId("chat-file-input"), files);

    await waitFor(() => expect(screen.getAllByTestId("attachment-chip")).toHaveLength(5));
  });

  it("removes a chip and deletes the blob server-side", async () => {
    const user = userEvent.setup();
    useChatStore.getState().setSelectedAgent("agent1", "Test Agent");
    useChatStore.getState().setConversationId("conv1");

    let deleteCalled = false;
    server.use(
      http.post("*/conversations/conv1/attachments", () =>
        HttpResponse.json(
          { storageRef: "ref-del", fileName: "a.txt", mimeType: "text/plain", sizeBytes: 1, forwardableInline: true },
          { status: 201 },
        ),
      ),
      http.delete("*/conversations/conv1/attachments/:storageRef", () => {
        deleteCalled = true;
        return HttpResponse.json({ deleted: true });
      }),
    );

    renderWithProviders(<ChatPanel />);
    await user.upload(screen.getByTestId("chat-file-input"), new File(["x"], "a.txt", { type: "text/plain" }));
    await screen.findByTestId("attachment-chip");
    await waitFor(() => expect(screen.getByTestId("attachment-remove")).toBeInTheDocument());

    await user.click(screen.getByTestId("attachment-remove"));

    await waitFor(() => expect(screen.queryByTestId("attachment-chip")).not.toBeInTheDocument());
    await waitFor(() => expect(deleteCalled).toBe(true));
  });

  it("renders an image thumbnail chip for image uploads", async () => {
    const user = userEvent.setup();
    const origCreate = URL.createObjectURL;
    URL.createObjectURL = vi.fn(() => "blob:mock");
    useChatStore.getState().setSelectedAgent("agent1", "Test Agent");
    useChatStore.getState().setConversationId("conv1");

    server.use(
      http.post("*/conversations/conv1/attachments", () =>
        HttpResponse.json(
          { storageRef: "ref-img", fileName: "pic.png", mimeType: "image/png", sizeBytes: 9, forwardableInline: true },
          { status: 201 },
        ),
      ),
    );

    try {
      renderWithProviders(<ChatPanel />);
      await user.upload(screen.getByTestId("chat-file-input"), new File(["x"], "pic.png", { type: "image/png" }));
      const chip = await screen.findByTestId("attachment-chip");
      const img = chip.querySelector("img");
      expect(img).toHaveAttribute("src", "blob:mock");
    } finally {
      URL.createObjectURL = origCreate;
    }
  });

  it("warns that an oversized attachment was stored but not sent to the model", async () => {
    const user = userEvent.setup();
    useChatStore.getState().setSelectedAgent("agent1", "Test Agent");
    useChatStore.getState().setConversationId("conv1");

    server.use(
      http.post("*/conversations/conv1/attachments", () =>
        HttpResponse.json(
          { storageRef: "ref-big", fileName: "big.txt", mimeType: "text/plain", sizeBytes: 15000000, forwardableInline: false },
          { status: 201 },
        ),
      ),
      http.post("*/agents/conv1", () => HttpResponse.json({ conversationOutputs: [] })),
    );

    renderWithProviders(<ChatPanel />);
    await user.upload(screen.getByTestId("chat-file-input"), new File(["x"], "big.txt", { type: "text/plain" }));
    await screen.findByTestId("attachment-chip");
    await user.click(screen.getByTestId("chat-send"));

    // The sent user bubble flags that the file was not forwarded to the model.
    expect(await screen.findByTestId("attachment-not-forwarded")).toBeInTheDocument();
  });

  it("displays rerun button after error and runs rerun mutation", async () => {
    const user = userEvent.setup();
    useChatStore.getState().setSelectedAgent("agent1", "Test Agent");
    useChatStore.getState().setConversationId("conv1");
    useChatStore.getState().addMessage({
      id: "m1",
      role: "agent",
      content: "⚠️ Error: Something went wrong",
      isError: true,
      timestamp: Date.now(),
    });

    server.use(
      http.post("*/agents/conv1/rerun", () => {
        return new HttpResponse(null, { status: 200 });
      }),
      http.get("*/agents/conv1", () => {
        return HttpResponse.json({
          conversationSteps: [
            {
              conversationStep: [
                { key: "input:initial", value: "hello" }
              ]
            }
          ],
          conversationOutputs: [
            {
              output: [{ type: "text", text: "Successfully rerun step!" }],
            },
          ],
        });
      })
    );

    renderWithProviders(<ChatPanel />);

    const rerunBtn = screen.getByTestId("rerun-btn");
    expect(rerunBtn).toBeInTheDocument();

    await user.click(rerunBtn);

    await waitFor(() => {
      expect(screen.getByText("Successfully rerun step!")).toBeInTheDocument();
    });
  });

  it("handles undo and redo conversation mutations", async () => {
    const user = userEvent.setup();
    useChatStore.getState().setSelectedAgent("agent1", "Test Agent");
    useChatStore.getState().setConversationId("conv1");
    useChatStore.getState().setUndoRedo(true, true);

    server.use(
      http.post("*/agents/conv1/undo", () => {
        return HttpResponse.json({
          agentId: "agent1",
          agentVersion: 1,
          conversationId: "conv1",
          conversationSteps: [],
          conversationOutputs: [],
          redoAvailable: true,
        });
      }),
      http.post("*/agents/conv1/redo", () => {
        return HttpResponse.json({
          agentId: "agent1",
          agentVersion: 1,
          conversationId: "conv1",
          conversationSteps: [],
          conversationOutputs: [],
          redoAvailable: false,
        });
      })
    );

    renderWithProviders(<ChatPanel />);

    const undoBtn = screen.getByTestId("undo-btn");
    const redoBtn = screen.getByTestId("redo-btn");

    expect(undoBtn).toBeEnabled();
    expect(redoBtn).toBeEnabled();

    await user.click(undoBtn);
    await user.click(redoBtn);
  });

  it("holds every other way of changing the conversation while an undo is in flight", async () => {
    // The undo finishes by replacing the transcript with a fresh read, so a
    // send, quick reply or redo issued meanwhile would race that read.
    const user = userEvent.setup();
    useChatStore.getState().setSelectedAgent("agent1", "Test Agent");
    useChatStore.getState().setConversationId("conv1");
    useChatStore.getState().setUndoRedo(true, true);
    useChatStore.getState().setQuickReplies(["Yes"]);
    server.use(
      // Never answers: the assertions read the in-flight state.
      http.post("*/agents/conv1/undo", () => new Promise<never>(() => {})),
    );

    renderWithProviders(<ChatPanel />);
    // Sends open once the agent's review lookup has answered.
    await waitFor(() => expect(screen.getByTestId("chat-input")).toBeEnabled());
    expect(screen.getByTestId("quick-reply-btn")).toBeInTheDocument();

    await user.click(screen.getByTestId("undo-btn"));

    await waitFor(() => expect(screen.getByTestId("chat-input")).toBeDisabled());
    expect(screen.queryByTestId("quick-reply-btn")).not.toBeInTheDocument();
    expect(screen.queryByTestId("redo-btn")).not.toBeInTheDocument();
  });

  it("offers no undo, redo or send while a rerun is in flight", async () => {
    const user = userEvent.setup();
    useChatStore.getState().setSelectedAgent("agent1", "Test Agent");
    useChatStore.getState().setConversationId("conv1");
    useChatStore.getState().setUndoRedo(true, true);
    useChatStore.getState().addMessage({
      id: "m1",
      role: "agent",
      content: "⚠️ Error: Something went wrong",
      isError: true,
      timestamp: Date.now(),
    });
    server.use(http.post("*/agents/conv1/rerun", () => new Promise<never>(() => {})));

    renderWithProviders(<ChatPanel />);
    expect(screen.getByTestId("undo-btn")).toBeInTheDocument();

    await user.click(screen.getByTestId("rerun-btn"));

    await waitFor(() => expect(screen.queryByTestId("undo-btn")).not.toBeInTheDocument());
    expect(screen.queryByTestId("redo-btn")).not.toBeInTheDocument();
    expect(screen.getByTestId("chat-input")).toBeDisabled();
  });

  it("preselects the agent from ?agentId= but does NOT auto-start a conversation", async () => {
    // Auto-starting from a URL param let a crafted link silently open a
    // conversation as the admin the moment the page loaded. A deep link may only
    // PRESELECT; starting stays an explicit user action.
    let started = false;
    server.use(
      http.get("*/agentstore/agents/descriptors", () => {
        return HttpResponse.json([
          {
            resource: "eddi://ai.labs.agent/agentstore/agents/agent-query-1?version=1",
            name: "Auto Started Agent",
            description: "Loaded via query param",
          },
        ]);
      }),
      http.get("*/documentdescriptor/descriptors/agentstore/agents/agent-query-1", () => {
        return HttpResponse.json({
          resource: "eddi://ai.labs.agent/agentstore/agents/agent-query-1?version=1",
          name: "Auto Started Agent",
          description: "Loaded via query param",
        });
      }),
      http.get("*/deployment/production/agentstore/agents/agent-query-1/version/1", () => {
        return HttpResponse.json({ status: "READY" });
      }),
      http.post("*/agents/agent-query-1/start", () => {
        started = true;
        return HttpResponse.json(null, {
          status: 201,
          headers: {
            Location: "eddi://ai.labs.conversation/conversationstore/conversations/conv-query",
          },
        });
      }),
    );

    renderWithProviders(<ChatPanel />, { initialRoute: "/?agentId=agent-query-1" });

    // The agent is preselected...
    await waitFor(() => {
      expect(useChatStore.getState().selectedAgentId).toBe("agent-query-1");
    });
    // ...but no conversation was started and no /start call was made.
    expect(useChatStore.getState().conversationId).toBeNull();
    expect(started).toBe(false);

    // The explicit start is offered instead — without it the input stays disabled
    // and the user has to re-pick the agent they were deep-linked to.
    const user = userEvent.setup();
    await user.click(await screen.findByTestId("open-chat"));
    await waitFor(() => {
      expect(useChatStore.getState().conversationId).not.toBeNull();
    });
    expect(screen.queryByTestId("open-chat")).not.toBeInTheDocument();
  });

  it("ignores ?agentName= and resolves the display name from the deployed list", async () => {
    server.use(
      http.get("*/agentstore/agents/descriptors", () => {
        return HttpResponse.json([
          {
            resource: "eddi://ai.labs.agent/agentstore/agents/agent-query-1?version=1",
            name: "Real Agent Name",
            description: "Loaded via query param",
          },
        ]);
      }),
      http.get("*/documentdescriptor/descriptors/agentstore/agents/agent-query-1", () => {
        return HttpResponse.json({
          resource: "eddi://ai.labs.agent/agentstore/agents/agent-query-1?version=1",
          name: "Real Agent Name",
          description: "Loaded via query param",
        });
      }),
      http.get("*/deployment/production/agentstore/agents/agent-query-1/version/1", () => {
        return HttpResponse.json({ status: "READY" });
      }),
    );

    renderWithProviders(<ChatPanel />, {
      initialRoute: "/?agentId=agent-query-1&agentName=%3Cb%3EInjected%3C%2Fb%3E",
    });

    await waitFor(() => {
      expect(useChatStore.getState().selectedAgentId).toBe("agent-query-1");
    });
    // The attacker-supplied name must never win over the deployed-list name.
    expect(useChatStore.getState().selectedAgentName).toBe("Real Agent Name");
  });
});

describe("ChatPanel — shared live status line", () => {
  it("shows the operator-style status line once turn events arrive", () => {
    useChatStore.getState().setSelectedAgent("agent1", "Test Agent");
    useChatStore.getState().setConversationId("conv1");
    useChatStore.getState().addMessage({ id: "u1", role: "user", content: "hi", timestamp: Date.now() });
    useChatStore.getState().setProcessing(true);
    useDebugStore.setState({
      // Not bound to an earlier test's conversation: the turn is conv1's own.
      boundConversationId: null,
      currentTurnEvents: [
        { type: "task_start", taskType: "ai.labs.httpcalls", taskId: "1", index: 0, timestamp: Date.now() },
      ],
    });

    renderWithProviders(<ChatPanel />);

    expect(screen.getByTestId("chat-activity-live-status")).toBeInTheDocument();
    expect(screen.getByText(/Thinking/)).toBeInTheDocument();
  });
});
