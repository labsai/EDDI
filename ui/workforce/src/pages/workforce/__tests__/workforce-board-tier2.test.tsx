import { describe, it, expect, beforeEach, afterEach, vi } from "vitest";
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { QueryClientProvider, type QueryClient } from "@tanstack/react-query";
import { StrictMode } from "react";
import { MemoryRouter, Route, Routes, useLocation } from "react-router-dom";
import { http, HttpResponse } from "msw";
import { toast } from "sonner";
import { ThemeProvider } from "@eddi/ui";
import { createTestQueryClient } from "@eddi/app-kit/test/test-utils";
import { server } from "@eddi/app-kit/test/mocks/server";
import { AuthContext, GUEST_CONTEXT, type AuthUser } from "@eddi/app-kit/components/auth/auth-context";
import { useGroupStreamStore } from "@eddi/app-kit/hooks/use-group-discussion-stream";
import { addHandoff, clearWorkforceHandoffs, readHandoffs } from "@eddi/app-kit/lib/workforce-handoffs";
import { WorkforceBoard } from "@/pages/workforce/workforce-board";
import { workforceTeamStart } from "@/lib/workforce-team-start";

/**
 * Tier 2 on the team board: a question handed in from Home or a chat starts a
 * session once (T2.1, T2.2), a HUMAN member's turn says whose it is (T2.1),
 * and the session's shared artifacts open in a side panel with their versions
 * (T2.6).
 */

class ResizeObserverMock {
  observe() {}
  unobserve() {}
  disconnect() {}
}
window.ResizeObserver = ResizeObserverMock;

const encoder = new TextEncoder();
const frame = (type: string, data: unknown) => encoder.encode(`event: ${type}\ndata: ${JSON.stringify(data)}\n\n`);

function conversationDoc(id: string, overrides: Record<string, unknown> = {}) {
  return {
    id,
    groupId: "grp1",
    userId: "alice",
    state: "COMPLETED",
    originalQuestion: "Ship it?",
    transcript: [
      { speakerAgentId: "agent1", speakerDisplayName: "Support Agent", content: "Yes.", phase: "Opinions", type: "OPINION", timestamp: new Date().toISOString() },
    ],
    memberConversationIds: {},
    currentPhaseIndex: 0,
    currentPhaseName: "Opinions",
    synthesizedAnswer: null,
    depth: 0,
    taskList: null,
    dynamicMembers: [],
    createdAgentIds: [],
    availableActions: [],
    created: new Date().toISOString(),
    lastModified: new Date().toISOString(),
    ...overrides,
  };
}

function LocationProbe() {
  const location = useLocation();
  return (
    <div data-testid="location">
      {location.pathname}
      {location.search}|{location.state ? "state" : "no-state"}
    </div>
  );
}

function renderBoard(entry: string | { pathname: string; search?: string; state?: unknown }, user: Partial<AuthUser> | null = null) {
  // StrictMode runs effects twice on mount, as a dev build does: a question
  // handed in must still start one session.
  const client = createTestQueryClient();
  const view = render(
    <StrictMode>
    <AuthContext.Provider
      value={
        user
          ? { ...GUEST_CONTEXT, method: "keycloak", roles: ["eddi-user"], user: { firstName: "", lastName: "", fullName: "", email: "", username: "", ...user } }
          : GUEST_CONTEXT
      }
    >
      <MemoryRouter initialEntries={[entry]}>
        <QueryClientProvider client={client}>
          <ThemeProvider defaultTheme="light" storageKey="eddi-theme-test">
            <Routes>
              <Route
                path="/workforce/:boardId"
                element={
                  <>
                    <WorkforceBoard />
                    <LocationProbe />
                  </>
                }
              />
            </Routes>
          </ThemeProvider>
        </QueryClientProvider>
      </MemoryRouter>
    </AuthContext.Provider>
    </StrictMode>,
  );
  return { ...view, client };
}

describe("WorkforceBoard — a question handed in", () => {
  afterEach(() => {
    useGroupStreamStore.getState().resetStream("grp1");
    clearWorkforceHandoffs();
  });

  it("starts one new session with it, drops it from the history entry, and links the hand-off", async () => {
    const bodies: string[] = [];
    server.use(
      http.post("*/groups/:groupId/conversations/stream", async ({ request }) => {
        bodies.push(await request.text());
        const body = new ReadableStream<Uint8Array>({
          start(controller) {
            controller.enqueue(frame("group_start", { groupConversationId: "gc-handed", question: "Should we ship?" }));
          },
        });
        return new HttpResponse(body, { headers: { "Content-Type": "text/event-stream" } });
      }),
      http.get("*/groups/:groupId/conversations/:convId", ({ params }) =>
        HttpResponse.json(conversationDoc(String(params.convId), { state: "IN_PROGRESS", transcript: [] })),
      ),
    );
    const handoff = addHandoff(null, {
      from: { agentId: "agent1", agentName: "Support Bot", conversationId: "conv1", afterStep: 1 },
      to: { kind: "team", id: "grp1", name: "Product Review Panel", version: 1, conversationId: null },
      question: "Should we ship?",
    });
    const start = workforceTeamStart("grp1", "Should we ship?", { version: 1, handoffId: handoff.id });
    const [pathname, search] = start.to.split("?");
    renderBoard({ pathname: pathname!, search: `?${search}`, state: start.state });

    await waitFor(() => expect(bodies).toHaveLength(1));
    expect(JSON.parse(bodies[0]!).question).toBe("Should we ship?");
    await waitFor(() => expect(screen.getByTestId("location")).toHaveTextContent("no-state"));
    await waitFor(() => expect(readHandoffs(null)[0]!.to.conversationId).toBe("gc-handed"));
    // Once: the board re-rendering does not start it again.
    await new Promise((r) => setTimeout(r, 50));
    expect(bodies).toHaveLength(1);
    // The session shows where its question came from.
    expect(await screen.findByTestId("board-handoff-marker")).toHaveTextContent(
      "Handed over from your chat with Support Bot.",
    );
  });

  it("hands the question back to the composer when its start is refused", async () => {
    server.use(
      http.post("*/groups/:groupId/conversations/stream", () =>
        new HttpResponse("no budget left", { status: 400, headers: { "Content-Type": "text/plain" } }),
      ),
    );
    const handoff = addHandoff(null, {
      from: { agentId: "agent1", agentName: "Support Bot", conversationId: "conv1", afterStep: 1 },
      to: { kind: "team", id: "grp1", name: "Product Review Panel", version: 1, conversationId: null },
      question: "Should we ship?",
    });
    const start = workforceTeamStart("grp1", "Should we ship?", { version: 1, handoffId: handoff.id });
    const [pathname, search] = start.to.split("?");
    renderBoard({ pathname: pathname!, search: `?${search}`, state: start.state });

    fireEvent.click(await screen.findByTestId("board-error-start-over"));
    await waitFor(() => expect(screen.getByRole("textbox")).toHaveValue("Should we ship?"));
    expect(readHandoffs(null)[0]!.to.conversationId).toBeNull();
  });

  it("holds a question that arrives while a discussion streams, until the person starts it", async () => {
    const bodies: string[] = [];
    server.use(
      http.post("*/groups/:groupId/conversations/stream", async ({ request }) => {
        bodies.push(await request.text());
        const body = new ReadableStream<Uint8Array>({
          start(controller) {
            controller.enqueue(frame("group_start", { groupConversationId: "gc-held", question: "Should we ship?" }));
          },
        });
        return new HttpResponse(body, { headers: { "Content-Type": "text/event-stream" } });
      }),
      http.get("*/groups/:groupId/conversations/:convId", ({ params }) =>
        HttpResponse.json(conversationDoc(String(params.convId), { state: "IN_PROGRESS", transcript: [] })),
      ),
    );
    useGroupStreamStore.getState().update("grp1", (s) => ({ ...s, isStreaming: true }));
    const start = workforceTeamStart("grp1", "Should we ship?", { version: 1 });
    const [pathname, search] = start.to.split("?");
    renderBoard({ pathname: pathname!, search: `?${search}`, state: start.state });

    const held = await screen.findByTestId("board-held-question");
    expect(held).toHaveTextContent("Should we ship?");
    expect(screen.getByTestId("board-held-question-start")).toBeDisabled();
    await waitFor(() => expect(screen.getByTestId("location")).toHaveTextContent("no-state"));

    // The running discussion ends: nothing starts by itself.
    useGroupStreamStore.getState().update("grp1", (s) => ({ ...s, isStreaming: false }));
    await waitFor(() => expect(screen.getByTestId("board-held-question-start")).not.toBeDisabled());
    await new Promise((r) => setTimeout(r, 50));
    expect(bodies).toHaveLength(0);

    fireEvent.click(screen.getByTestId("board-held-question-start"));
    await waitFor(() => expect(bodies).toHaveLength(1));
    expect(screen.queryByTestId("board-held-question")).toBeNull();
  });

  it("can discard a held question", async () => {
    useGroupStreamStore.getState().update("grp1", (s) => ({ ...s, isStreaming: true }));
    const start = workforceTeamStart("grp1", "Should we ship?", { version: 1 });
    const [pathname, search] = start.to.split("?");
    renderBoard({ pathname: pathname!, search: `?${search}`, state: start.state });
    fireEvent.click(await screen.findByTestId("board-held-question-discard"));
    expect(screen.queryByTestId("board-held-question")).toBeNull();
  });

  it("ignores a question meant for another team", async () => {
    const posted = vi.fn();
    server.use(http.post("*/groups/:groupId/conversations/stream", () => {
      posted();
      return new HttpResponse(null, { status: 500 });
    }));
    const start = workforceTeamStart("other-team", "Hello");
    renderBoard({ pathname: "/workforce/grp1", state: start.state });
    await screen.findByTestId("new-discussion-btn");
    await new Promise((r) => setTimeout(r, 50));
    expect(posted).not.toHaveBeenCalled();
  });
});

describe("WorkforceBoard — a HUMAN member's turn", () => {
  const pending = {
    state: "AWAITING_HUMAN_INPUT",
    pendingHumanInput: {
      memberId: "gregor@example.com",
      displayName: "Gregor",
      renderedPrompt: "Your view on the launch?",
      onTimeout: "SKIP_TURN",
      requestedAt: new Date().toISOString(),
    },
    availableActions: ["submitHumanInput"],
  };

  beforeEach(() => {
    server.use(
      http.get("*/groups/:groupId/conversations/:convId", ({ params }) =>
        HttpResponse.json(conversationDoc(String(params.convId), pending)),
      ),
    );
  });

  it("tells the member it is their turn, and announces it", async () => {
    renderBoard("/workforce/grp1?conversation=gc-h", { username: "gregor@example.com" });
    expect(await screen.findByRole("region", { name: "It's your turn, Gregor" })).toBeInTheDocument();
    expect(screen.getByTestId("board-team-announcement")).toHaveTextContent("It's your turn in this discussion.");
  });

  it("tells anyone else whose turn it is and who may answer", async () => {
    renderBoard("/workforce/grp1?conversation=gc-h", { username: "alice" });
    expect(await screen.findByRole("region", { name: "Gregor's turn" })).toBeInTheDocument();
    expect(screen.getByTestId("human-turn-who-may-answer")).toBeInTheDocument();
    expect(screen.getByTestId("board-team-announcement")).toHaveTextContent("The discussion is waiting for Gregor.");
  });

  it("says plainly who may answer when the server refuses the submission", async () => {
    const error = vi.spyOn(toast, "error");
    server.use(
      http.post("*/groups/:groupId/conversations/:gcId/human-input", () =>
        HttpResponse.json({ error: "FORBIDDEN", message: "Access denied" }, { status: 403 }),
      ),
    );
    renderBoard("/workforce/grp1?conversation=gc-h", { username: "alice" });
    fireEvent.change(await screen.findByTestId("human-turn-input"), { target: { value: "I think yes" } });
    fireEvent.click(screen.getByTestId("human-turn-submit"));
    await waitFor(() =>
      expect(error).toHaveBeenCalledWith(
        "Only the member whose turn it is, or an administrator, can answer this turn.",
      ),
    );
    error.mockRestore();
  });
});

describe("WorkforceBoard — shared artifacts with versions", () => {
  const artifacts = [
    {
      id: "art1",
      groupConversationId: "gc-a",
      ownerUserId: "alice",
      name: "Launch plan",
      type: "MARKDOWN",
      content: "Ship on **Friday**.",
      version: 2,
      lastEditorAgentId: "agent1",
      status: "DRAFT",
      history: [{ content: "Ship on Monday.", editorAgentId: "agent2", version: 1, at: "2026-11-01T10:00:00Z" }],
      createdAt: "2026-11-01T10:00:00Z",
      updatedAt: "2026-11-02T10:00:00Z",
    },
  ];

  it("offers no artifacts button for a session without any", async () => {
    server.use(
      http.get("*/groups/:groupId/conversations/:convId", ({ params }) => HttpResponse.json(conversationDoc(String(params.convId)))),
    );
    renderBoard("/workforce/grp1?conversation=gc-a");
    await screen.findByTestId("new-discussion-btn");
    await screen.findByText("Yes.");
    expect(screen.queryByTestId("artifacts-toggle")).toBeNull();
  });

  it("opens them in a side panel, switches versions, and gives focus back on Escape", async () => {
    server.use(
      http.get("*/groups/:groupId/conversations/:convId", ({ params }) =>
        HttpResponse.json(conversationDoc(String(params.convId), { artifacts })),
      ),
    );
    renderBoard("/workforce/grp1?conversation=gc-a");
    const toggle = await screen.findByTestId("artifacts-toggle");
    expect(toggle).toHaveAccessibleName("Shared artifacts (1)");
    toggle.focus();
    fireEvent.click(toggle);
    expect(toggle).toHaveAttribute("aria-expanded", "true");

    const close = await screen.findByTestId("artifacts-drawer-close");
    await waitFor(() => expect(close).toHaveFocus());
    expect(screen.getByRole("dialog", { name: "Shared artifacts panel" })).toBeInTheDocument();
    expect(screen.getByTestId("artifact-version-content")).toHaveTextContent("Ship on Friday.");

    fireEvent.change(screen.getByTestId("artifact-version-select"), { target: { value: "1" } });
    expect(screen.getByTestId("artifact-version-content")).toHaveTextContent("Ship on Monday.");
    expect(screen.getByTestId("artifact-older-version")).toBeInTheDocument();

    fireEvent.keyDown(document, { key: "Escape" });
    await waitFor(() => expect(screen.queryByTestId("artifacts-drawer")).toBeNull());
    await waitFor(() => expect(toggle).toHaveFocus());
  });
});

describe("WorkforceBoard — the team's evidence sheets", () => {
  const sheet = {
    id: "s1",
    ownerGroupId: "grp1",
    title: "Tram line facts",
    status: "OPEN",
    version: 2,
    claims: [
      { id: "c1", text: "The council voted 12 to 3.", status: "DISPUTED", note: "The minutes say 11 to 4.", sources: [{ url: "javascript:alert(1)", publisher: "Blog" }, { url: "https://council.example.org/minutes", publisher: "Council" }] },
    ],
  };
  const conversation = () =>
    http.get("*/groups/:groupId/conversations/:convId", ({ params }) => HttpResponse.json(conversationDoc(String(params.convId))));

  it("shows claims, status, correction and only safe links", async () => {
    server.use(conversation(), http.get("*/groupstore/groups/:groupId/evidence", () => HttpResponse.json([sheet])));
    renderBoard("/workforce/grp1?conversation=gc-a");
    const toggle = await screen.findByTestId("evidence-toggle");
    expect(toggle).toHaveAccessibleName("Evidence sheets (1)");
    toggle.focus();
    fireEvent.click(toggle);
    await waitFor(() => expect(screen.getByTestId("evidence-drawer-close")).toHaveFocus());
    fireEvent.click((await screen.findByTestId("evidence-sheet-s1")).querySelector("summary")!);
    const claim = await screen.findByTestId("evidence-claim-c1");
    expect(claim).toHaveTextContent("Disputed");
    expect(claim).toHaveTextContent("The minutes say 11 to 4.");
    // One link only: the Council's. The javascript: source is plain text.
    const link = screen.getByTestId("evidence-source-link");
    expect(link).toHaveTextContent("Council");
    expect(link).toHaveAttribute("rel", "noopener noreferrer");
    fireEvent.keyDown(document, { key: "Escape" });
    await waitFor(() => expect(screen.queryByTestId("evidence-drawer")).toBeNull());
  });

  const evidenceQuery = (client: QueryClient) =>
    client.getQueryCache().getAll().find((query) => JSON.stringify(query.queryKey).includes("evidence"));

  it.each([
    ["there are none", () => HttpResponse.json([])],
    ["the caller may not read them", () => new HttpResponse(null, { status: 403 })],
    ["the team is not found", () => new HttpResponse(null, { status: 404 })],
  ])("offers no button when %s", async (_name, answer) => {
    server.use(conversation(), http.get("*/groupstore/groups/:groupId/evidence", answer));
    const { client } = renderBoard("/workforce/grp1?conversation=gc-a");
    await screen.findByText("Yes.");
    await waitFor(() => expect(evidenceQuery(client)?.state.status).toMatch(/success|error/));
    expect(screen.queryByTestId("evidence-toggle")).toBeNull();
  });

  it("offers the button when loading fails, says why in the panel, and loads on retry", async () => {
    let failing = true;
    server.use(
      conversation(),
      http.get("*/groupstore/groups/:groupId/evidence", () =>
        failing ? new HttpResponse(null, { status: 500 }) : HttpResponse.json([sheet]),
      ),
    );
    renderBoard("/workforce/grp1?conversation=gc-a");
    const toggle = await screen.findByTestId("evidence-toggle");
    expect(toggle).toHaveAccessibleName("Evidence sheets");
    fireEvent.click(toggle);
    const retry = await screen.findByTestId("evidence-retry");

    failing = false;
    fireEvent.click(retry);

    expect(await screen.findByTestId("evidence-sheet-s1")).toBeInTheDocument();
    expect(screen.getByTestId("evidence-toggle")).toHaveAccessibleName("Evidence sheets (1)");
  });

  it("closes the panel when the last sheet goes, and does not reopen it by itself", async () => {
    let sheets: unknown[] = [sheet];
    server.use(conversation(), http.get("*/groupstore/groups/:groupId/evidence", () => HttpResponse.json(sheets)));
    const { client } = renderBoard("/workforce/grp1?conversation=gc-a");
    fireEvent.click(await screen.findByTestId("evidence-toggle"));
    expect(await screen.findByTestId("evidence-drawer")).toBeInTheDocument();

    sheets = [];
    await evidenceQuery(client)!.fetch();
    await waitFor(() => expect(screen.queryByTestId("evidence-toggle")).toBeNull());

    sheets = [sheet];
    await evidenceQuery(client)!.fetch();
    expect(await screen.findByTestId("evidence-toggle")).toHaveAttribute("aria-expanded", "false");
    expect(screen.queryByTestId("evidence-drawer")).toBeNull();
  });

  it("looks again when a discussion it polls finishes, also from an empty list", async () => {
    let state = "IN_PROGRESS";
    let sheets: unknown[] = [];
    server.use(
      http.get("*/groups/:groupId/conversations/:convId", ({ params }) => HttpResponse.json(conversationDoc(String(params.convId), { state }))),
      http.get("*/groupstore/groups/:groupId/evidence", () => HttpResponse.json(sheets)),
    );
    const { client } = renderBoard("/workforce/grp1?conversation=gc-a");
    await screen.findByText("Yes.");
    await waitFor(() => expect(evidenceQuery(client)?.state.status).toBe("success"));

    sheets = [sheet];
    state = "COMPLETED";
    await client.refetchQueries({ queryKey: ["groupConversations", "grp1", "gc-a"], exact: true });

    expect(await screen.findByTestId("evidence-toggle")).toBeInTheDocument();
  });

  it("closes the panel when past discussions are opened from the empty board", async () => {
    server.use(http.get("*/groupstore/groups/:groupId/evidence", () => HttpResponse.json([sheet])));
    renderBoard("/workforce/grp1");
    const viewPast = await screen.findByTestId("board-view-past");
    fireEvent.click(await screen.findByTestId("evidence-toggle"));
    expect(await screen.findByTestId("evidence-drawer")).toBeInTheDocument();

    fireEvent.click(viewPast);

    await waitFor(() => expect(screen.queryByTestId("evidence-drawer")).toBeNull());
  });

  it("does not ask for them as an end user, who is refused", async () => {
    let asked = false;
    server.use(
      conversation(),
      http.get("*/groupstore/groups/:groupId/evidence", () => {
        asked = true;
        return HttpResponse.json([sheet]);
      }),
    );
    renderBoard("/workforce/grp1?conversation=gc-a", { username: "alice" });
    await screen.findByText("Yes.");
    expect(screen.queryByTestId("evidence-toggle")).toBeNull();
    expect(asked).toBe(false);
  });
});
