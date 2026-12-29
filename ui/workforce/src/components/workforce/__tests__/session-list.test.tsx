import { describe, it, expect, beforeEach, afterEach, vi } from "vitest";
import { screen, waitFor, fireEvent, within } from "@testing-library/react";
import { http, HttpResponse } from "msw";
import { renderWithProviders } from "@eddi/app-kit/test/test-utils";
import { server } from "@eddi/app-kit/test/mocks/server";
import { useLocation } from "react-router-dom";
import { SessionList } from "@/components/workforce/session-list";
import { useChatStore } from "@eddi/app-kit/hooks/use-chat";

function LocationProbe() {
  const location = useLocation();
  return <span data-testid="location-probe">{location.pathname + location.search}</span>;
}

/**
 * The Workforce sidebar's conversations (T1.1), against the MSW backend:
 * grouped by date with the pinned ones on top, renamed inline, pinned and
 * deleted through the owner endpoints — optimistically, and put back when the
 * server refuses.
 */

interface Seen {
  method: string;
  path: string;
  body?: unknown;
}

let seen: Seen[];

/**
 * Local midday on a fixed date, so every fixture timestamp ("ten minutes ago",
 * "three days ago") lands in the date group the assertions expect. With the real
 * clock, conv3 (last active ten minutes ago) was "Yesterday" for the first ten
 * minutes after local midnight and the grouping test failed on main's CI.
 * Only `Date` is faked: MSW, `findBy` and `waitFor` keep their real timers.
 */
const FIXED_NOW = new Date(2026, 5, 17, 12, 0, 0);

beforeEach(() => {
  vi.useFakeTimers({ toFake: ["Date"] });
  vi.setSystemTime(FIXED_NOW);
  seen = [];
  useChatStore.getState().reset();
  server.events.removeAllListeners();
  server.events.on("request:start", async ({ request }) => {
    const url = new URL(request.url);
    if (!url.pathname.startsWith("/conversationstore/conversations/") || request.method === "GET") return;
    const body = request.method === "PATCH" ? await request.clone().json() : undefined;
    seen.push({ method: request.method, path: url.pathname, body });
  });
});

afterEach(() => {
  vi.useRealTimers();
});

describe("SessionList", () => {
  it("lists pinned chats first and every chat under its date group, by title or agent name and date", async () => {
    renderWithProviders(<SessionList />);
    const pinned = await screen.findByTestId("session-group-pinned");
    expect(within(pinned).getByTestId("session-chat-conv1-label")).toHaveTextContent("Where is order 1042?");
    const today = screen.getByTestId("session-group-today");
    expect(within(today).getByTestId("session-chat-conv3-label")).toHaveTextContent("Refund for a damaged parcel");
    // conv2 has no title: the agent's name and the date stand in.
    expect(screen.getByTestId("session-chat-conv2-label").textContent).toMatch(/·/);
    // Older than yesterday lands in a later group.
    fireEvent.click(screen.getByTestId("workforce-sessions-show-all"));
    expect(within(screen.getByTestId("session-group-previous7")).getByTestId("session-chat-conv7")).toBeInTheDocument();
    // Opens the conversation by both ids.
    expect(screen.getByTestId("session-chat-conv1")).toHaveAttribute(
      "href",
      "/workforce/chat?agentId=agent1&conversationId=conv1",
    );
  });

  it("lists the latest conversations first and the rest on request", async () => {
    renderWithProviders(<SessionList />);
    await screen.findByTestId("session-group-pinned");
    const rows = () => screen.getAllByTestId(/^session-(chat|team)-.*-label$/).length;
    const toggle = screen.getByTestId("workforce-sessions-show-all");
    const short = rows();
    expect(toggle).toHaveAttribute("aria-expanded", "false");
    fireEvent.click(toggle);
    expect(rows()).toBeGreaterThan(short);
    expect(toggle).toHaveAttribute("aria-expanded", "true");
    fireEvent.click(toggle);
    expect(rows()).toBe(short);
  });

  it("offers no Show all when the short list already holds every conversation", async () => {
    const { unmount } = renderWithProviders(<SessionList />);
    await screen.findByTestId("session-group-pinned");
    fireEvent.click(screen.getByTestId("workforce-sessions-show-all"));
    const labels = () => screen.getAllByTestId(/^session-(chat|team)-.*-label$/).map((el) => el.dataset.testid!);
    const all = labels();
    unmount();

    // Conversations waiting for an approval are listed however old they are.
    server.use(
      http.get("*/agents/pending-approvals", () =>
        HttpResponse.json(
          all.map((id) => ({
            conversationId: id.replace(/^session-(chat|team)-(.*)-label$/, "$2"),
            agentId: "agent1",
            pausedAt: new Date().toISOString(),
          })),
        ),
      ),
    );
    renderWithProviders(<SessionList />);
    await waitFor(() => expect(labels()).toHaveLength(all.length));
    expect(screen.queryByTestId("workforce-sessions-show-all")).not.toBeInTheDocument();
  });

  it("renames a chat inline and sends the title to the owner endpoint", async () => {
    renderWithProviders(<SessionList />);
    fireEvent.click(await screen.findByTestId("session-chat-conv3-rename"));
    const input = screen.getByTestId("session-chat-conv3-rename-input");
    fireEvent.change(input, { target: { value: "  Parcel   refund " } });
    fireEvent.keyDown(input, { key: "Enter" });

    expect(await screen.findByTestId("session-chat-conv3-label")).toHaveTextContent("Parcel refund");
    await waitFor(() =>
      expect(seen).toContainEqual({
        method: "PATCH",
        path: "/conversationstore/conversations/conv3",
        body: { title: "Parcel refund" },
      }),
    );
    // One request, though the field also blurred as it went away.
    expect(seen.filter((s) => s.method === "PATCH")).toHaveLength(1);
  });

  it("leaves the title alone on Escape", async () => {
    renderWithProviders(<SessionList />);
    fireEvent.click(await screen.findByTestId("session-chat-conv3-rename"));
    const input = screen.getByTestId("session-chat-conv3-rename-input");
    fireEvent.change(input, { target: { value: "Something else" } });
    fireEvent.keyDown(input, { key: "Escape" });
    expect(await screen.findByTestId("session-chat-conv3-label")).toHaveTextContent("Refund for a damaged parcel");
    expect(seen).toHaveLength(0);
  });

  it("puts the old title back when the server refuses the rename", async () => {
    server.use(
      http.patch("*/conversationstore/conversations/:id", () =>
        HttpResponse.json({ error: "Forbidden" }, { status: 403 }),
      ),
    );
    renderWithProviders(<SessionList />);
    fireEvent.click(await screen.findByTestId("session-chat-conv3-rename"));
    const input = screen.getByTestId("session-chat-conv3-rename-input");
    fireEvent.change(input, { target: { value: "Mine now" } });
    fireEvent.keyDown(input, { key: "Enter" });
    await waitFor(() =>
      expect(screen.getByTestId("session-chat-conv3-label")).toHaveTextContent("Refund for a damaged parcel"),
    );
  });

  it("pins a chat to the top, and unpins it", async () => {
    renderWithProviders(<SessionList />);
    fireEvent.click(await screen.findByTestId("session-chat-conv3-pin"));
    await waitFor(() =>
      expect(within(screen.getByTestId("session-group-pinned")).getByTestId("session-chat-conv3")).toBeInTheDocument(),
    );
    expect(seen).toContainEqual({
      method: "PATCH",
      path: "/conversationstore/conversations/conv3",
      body: { pinned: true },
    });

    fireEvent.click(screen.getByTestId("session-chat-conv1-pin"));
    await waitFor(() =>
      expect(within(screen.getByTestId("session-group-pinned")).queryByTestId("session-chat-conv1")).toBeNull(),
    );
    expect(seen).toContainEqual({
      method: "PATCH",
      path: "/conversationstore/conversations/conv1",
      body: { pinned: false },
    });
  });

  it("deletes a chat only after confirmation", async () => {
    renderWithProviders(<SessionList />);
    fireEvent.click(await screen.findByTestId("session-chat-conv2-delete"));
    expect(seen).toHaveLength(0);
    fireEvent.click(await screen.findByTestId("alert-dialog-confirm"));
    await waitFor(() => expect(screen.queryByTestId("session-chat-conv2")).toBeNull());
    expect(seen).toContainEqual({ method: "DELETE", path: "/conversationstore/conversations/conv2", body: undefined });
  });

  it("leaves the chat page for Home and clears the chat when the open chat is deleted", async () => {
    useChatStore.getState().setConversationId("conv2");
    renderWithProviders(
      <>
        <SessionList />
        <LocationProbe />
      </>,
      { initialRoute: "/workforce/chat?agentId=agent1&conversationId=conv2" },
    );
    fireEvent.click(await screen.findByTestId("session-chat-conv2-delete"));
    fireEvent.click(await screen.findByTestId("alert-dialog-confirm"));
    await waitFor(() => expect(screen.getByTestId("location-probe")).toHaveTextContent(/^\/workforce$/));
    expect(useChatStore.getState().conversationId).toBeNull();
  });

  it("stays put when a chat other than the open one is deleted", async () => {
    useChatStore.getState().setConversationId("conv3");
    renderWithProviders(
      <>
        <SessionList />
        <LocationProbe />
      </>,
      { initialRoute: "/workforce/chat?agentId=agent1&conversationId=conv3" },
    );
    fireEvent.click(await screen.findByTestId("session-chat-conv2-delete"));
    fireEvent.click(await screen.findByTestId("alert-dialog-confirm"));
    await waitFor(() => expect(seen.some((s) => s.method === "DELETE")).toBe(true));
    await waitFor(() => expect(screen.queryByTestId("session-chat-conv2")).toBeNull());
    expect(screen.getByTestId("location-probe")).toHaveTextContent("/workforce/chat?agentId=agent1&conversationId=conv3");
    expect(useChatStore.getState().conversationId).toBe("conv3");
  });

  it("brings a chat back when the delete is refused", async () => {
    server.use(
      http.delete("*/conversationstore/conversations/:id", () =>
        HttpResponse.json({ error: "Forbidden" }, { status: 403 }),
      ),
    );
    renderWithProviders(<SessionList />);
    fireEvent.click(await screen.findByTestId("session-chat-conv2-delete"));
    fireEvent.click(await screen.findByTestId("alert-dialog-confirm"));
    await waitFor(() => expect(screen.getByTestId("session-chat-conv2")).toBeInTheDocument());
  });

  it("keeps an old team session listed and marked while it is open through a handoff link", async () => {
    const session = (id: string, daysAgo: number) => ({
      id,
      groupId: "grp1",
      userId: "admin",
      state: "COMPLETED",
      originalQuestion: `Question ${id}`,
      transcript: [],
      memberConversationIds: {},
      lastModified: new Date(FIXED_NOW.getTime() - daysAgo * 86_400_000).toISOString(),
    });
    server.use(
      http.get("*/groups/:groupId/conversations", ({ params }) =>
        HttpResponse.json(
          params.groupId === "grp1"
            ? [...Array.from({ length: 12 }, (_, i) => session(`new${i}`, 0)), session("old", 300)]
            : [],
        ),
      ),
    );
    renderWithProviders(<SessionList />, { initialRoute: "/workforce/grp1?conversation=old&version=3" });
    expect(await screen.findByTestId("session-team-old")).toHaveAttribute("aria-current", "page");
    expect(screen.queryAllByTestId(/^session-team-new\d+$/).length).toBeLessThan(12);
  });

  it("lists team sessions by their question and does not list their members' conversations as chats", async () => {
    server.use(
      http.get("*/groups/:groupId/conversations", ({ params }) =>
        HttpResponse.json(
          params.groupId === "grp1"
            ? [
                {
                  id: "gc-x",
                  groupId: "grp1",
                  userId: "admin",
                  state: "COMPLETED",
                  originalQuestion: "Ship the redesign?",
                  transcript: [],
                  memberConversationIds: { agent1: "conv3" },
                  lastModified: new Date().toISOString(),
                },
              ]
            : [],
        ),
      ),
    );
    renderWithProviders(<SessionList />);
    expect(await screen.findByTestId("session-team-gc-x-label")).toHaveTextContent("Ship the redesign?");
    await waitFor(() => expect(screen.queryByTestId("session-chat-conv3")).toBeNull());
    // A team session has no rename or pin on the backend.
    expect(screen.queryByTestId("session-team-gc-x-rename")).toBeNull();
    expect(screen.queryByTestId("session-team-gc-x-pin")).toBeNull();
    expect(screen.getByTestId("session-team-gc-x-delete")).toBeInTheDocument();
  });

  it("marks a chat that is paused for approval (T2.3), and only that one", async () => {
    server.use(
      http.get("*/agents/pending-approvals", () =>
        HttpResponse.json([{ conversationId: "conv3", agentId: "agent1", pausedAt: new Date().toISOString() }]),
      ),
    );
    renderWithProviders(<SessionList />);
    const marker = await screen.findByTestId("session-chat-conv3-paused");
    expect(marker).toHaveTextContent("Waiting for approval");
    expect(screen.queryByTestId("session-chat-conv1-paused")).toBeNull();
  });
});
