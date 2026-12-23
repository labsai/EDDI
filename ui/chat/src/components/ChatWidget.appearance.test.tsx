/* ──────────────────────────────────────────────
   ChatWidget — the agent's appearance (B4): the name the chat shows, its
   accent colour and its conversation starters, from GET /agents/{id}/profile.
   The widget showed none of them ("Name the chat shows" reached Workforce's
   Home and nothing else), while chat-ui-embedding.md said it did.
   ────────────────────────────────────────────── */

import { describe, it, expect, vi, beforeEach, afterEach } from "vitest";
import { render, screen, waitFor, fireEvent } from "@testing-library/react";
import { ChatLocationProvider } from "@/components/ChatLocationProvider";
import { ChatWidget, applyAccentColor } from "./ChatWidget";
import { ChatProvider } from "@/store/chat-store";
import type { ChatConfig } from "@/types";

const originalFetch = globalThis.fetch;

afterEach(() => {
  globalThis.fetch = originalFetch;
  vi.restoreAllMocks();
  document.documentElement.style.removeProperty("--chat-accent");
});

beforeEach(() => {
  vi.spyOn(console, "error").mockImplementation(() => {});
  window.localStorage.clear();
});

const APPEARANCE = { displayName: "Ava", accentColor: "#0a7d55", starters: ["What can you do?", "Track my order"] };

function renderWidget(path = "/chat/production/agent-1", config?: Partial<ChatConfig>) {
  return render(
    <ChatProvider config={config}>
      <ChatLocationProvider initialPath={path}>
        <ChatWidget />
      </ChatLocationProvider>
    </ChatProvider>,
  );
}

function mockBackend(appearance: unknown = APPEARANCE) {
  const sent: string[] = [];
  globalThis.fetch = vi.fn(async (url: string | URL | Request, init?: RequestInit) => {
    const href = String(url);
    if (href.includes("/start")) {
      return new Response(null, { status: 201, headers: { Location: "/agents/conv-1" } });
    }
    if (href.includes("/profile")) {
      return new Response(JSON.stringify({ agentId: "agent-1", name: "support-bot-v3", appearance }), { status: 200 });
    }
    if (init?.method === "POST" && typeof init.body === "string") sent.push(init.body);
    return new Response(
      JSON.stringify({
        conversationId: "conv-1",
        agentName: "support-bot-v3",
        conversationState: "READY",
        conversationOutputs: [{ output: [{ type: "text", text: "Hello!" }] }],
      }),
      { status: 200 },
    );
  }) as typeof fetch;
  return sent;
}

/** The agent name in the header, or null when none is shown. */
function headerName(): string | null {
  return document.querySelector(".chat-header__agent-name")?.textContent ?? null;
}

/** The accent the widget applied, from the CSS variable it sets. */
function appliedAccent(): string {
  return document.documentElement.style.getPropertyValue("--chat-accent").trim().toLowerCase();
}

describe("ChatWidget — agent appearance", () => {
  it("shows the display name, the accent and the starters", async () => {
    mockBackend();
    renderWidget();
    await waitFor(() => expect(headerName()).toBe("Ava"));
    await waitFor(() => expect(appliedAccent()).toBe("#0a7d55"));
    const starters = await screen.findByTestId("conversation-starters");
    expect(starters).toHaveTextContent("What can you do?");
    expect(starters).toHaveTextContent("Track my order");
  });

  it("sends a starter as the user's message, then offers them no more", async () => {
    const sent = mockBackend();
    renderWidget();
    const starters = await screen.findByTestId("conversation-starters");
    const button = Array.from(starters.querySelectorAll("button")).find((b) => b.textContent === "Track my order")!;
    await waitFor(() => expect(button).not.toBeDisabled());
    fireEvent.click(button);
    await waitFor(() => expect(sent.some((body) => body.includes("Track my order"))).toBe(true));
    await waitFor(() => expect(screen.queryByTestId("conversation-starters")).not.toBeInTheDocument());
  });

  it("offers no starters when the embedder switched quick replies off", async () => {
    mockBackend();
    renderWidget("/chat/production/agent-1", { enableQuickReplies: false });
    await waitFor(() => expect(headerName()).toBe("Ava"));
    expect(screen.queryByTestId("conversation-starters")).not.toBeInTheDocument();
  });

  it("keeps the URL's accent and title over the agent's", async () => {
    mockBackend();
    renderWidget("/chat/production/agent-1?accentColor=%23ff0000&title=Shop");
    await waitFor(() => expect(screen.getByTestId("conversation-starters")).toBeInTheDocument());
    expect(appliedAccent()).toBe("#ff0000");
    // An explicit title replaces the agent name, the display name included.
    expect(headerName()).toBeNull();
  });

  it("keeps the embedder's accent over the agent's", async () => {
    mockBackend();
    renderWidget("/chat/production/agent-1", { accentColor: "#123456" });
    await waitFor(() => expect(headerName()).toBe("Ava"));
    expect(appliedAccent()).toBe("#123456");
  });

  it("falls back to the conversation's agent name without an appearance", async () => {
    mockBackend(null);
    renderWidget();
    await waitFor(() => expect(headerName()).toBe("support-bot-v3"));
    expect(screen.queryByTestId("conversation-starters")).not.toBeInTheDocument();
  });
});

describe("applyAccentColor", () => {
  // A new target resets the agent's appearance, so the accent becomes undefined.
  // Returning early kept the first agent's colour on the second one.
  it("clears every accent variable when there is no accent, or an unsafe one", () => {
    applyAccentColor("#0a7d55");
    expect(appliedAccent()).toBe("#0a7d55");
    expect(document.documentElement.style.getPropertyValue("--chat-qr-bg")).not.toBe("");
    applyAccentColor(undefined);
    expect(appliedAccent()).toBe("");
    expect(document.documentElement.style.getPropertyValue("--chat-qr-bg")).toBe("");
    expect(document.documentElement.style.getPropertyValue("--chat-user-bg")).toBe("");
    applyAccentColor("#123456");
    applyAccentColor("red;background:url(x)");
    expect(appliedAccent()).toBe("");
  });
});
