import { describe, it, expect, beforeEach, vi } from "vitest";
import { screen, waitFor, fireEvent, within } from "@testing-library/react";
import { http, HttpResponse } from "msw";
import { renderAs, renderPage } from "@eddi/app-kit/test/test-utils";
import { server } from "@eddi/app-kit/test/mocks/server";
import { WorkforceSidebar } from "@/components/workforce/workforce-sidebar";

/**
 * The Workforce navigation shell, previously at 0% coverage — which is why both
 * reported bugs lived here: the only route back to the dashboard was an
 * unlabelled logo, and no test noticed.
 */

const mockNavigate = vi.fn();
vi.mock("react-router-dom", async () => {
  const actual = await vi.importActual<typeof import("react-router-dom")>("react-router-dom");
  return { ...actual, useNavigate: () => mockNavigate };
});

class ResizeObserverMock {
  observe() {}
  unobserve() {}
  disconnect() {}
}
window.ResizeObserver = ResizeObserverMock;

function mockBoards(boards: Array<{ id: string; name: string }>) {
  server.use(
    http.get("*/groupstore/groups/descriptors", () =>
      HttpResponse.json(
        boards.map((b) => ({
          resource: `eddi://ai.labs.group/groupstore/groups/${b.id}?version=1`,
          name: b.name,
          description: "",
          createdOn: 0,
          lastModifiedOn: 0,
        })),
      ),
    ),
    http.get("*/groupstore/groups/:id", ({ params }) =>
      HttpResponse.json({
        name: boards.find((b) => b.id === String(params.id))?.name ?? "Group",
        description: "",
        style: "ROUND_TABLE",
        members: [{ agentId: "a1", displayName: "Ana" }],
      }),
    ),
  );
}

function render(path = "/workforce", pattern = "/workforce", collapsed = false) {
  return renderPage(
    path,
    <WorkforceSidebar collapsed={collapsed} onToggle={() => {}} />,
    pattern,
  );
}

beforeEach(() => {
  mockNavigate.mockClear();
  server.resetHandlers();
});

describe("WorkforceSidebar", () => {
  it("offers a labelled route back to Home", async () => {
    // The reported bug: from Insights there was no way back, because the only
    // link home was the unlabelled logo.
    mockBoards([]);
    render();

    const home = await screen.findByTestId("workforce-home-link");
    expect(home).toHaveTextContent("Home");
    expect(home).toHaveAttribute("href", "/workforce");
  });

  it("links to Insights and to the wizard", async () => {
    mockBoards([]);
    render();

    expect((await screen.findByText(/insights/i)).closest("a")).toHaveAttribute(
      "href",
      "/workforce/analytics",
    );
    expect(screen.getByRole("link", { name: "New agent team" })).toHaveAttribute(
      "href",
      "/workforce/new",
    );
  });

  it("links every role to what is remembered about them (T2.4), named even when collapsed", async () => {
    mockBoards([]);
    const { unmount } = render("/workforce/memory", "/workforce/memory");
    const link = await screen.findByTestId("workforce-memory-link");
    expect(link).toHaveAttribute("href", "/workforce/memory");
    expect(link).toHaveTextContent("My memory");
    expect(link).toHaveAttribute("aria-current", "page");
    unmount();

    render("/workforce", "/workforce", true);
    const collapsed = await screen.findByTestId("workforce-memory-link");
    expect(collapsed).toHaveAccessibleName("My memory");
    expect(collapsed).not.toHaveAttribute("aria-current");
  });

  it("lists agent teams from the backend", async () => {
    mockBoards([
      { id: "b1", name: "Launch review" },
      { id: "b2", name: "Risk board" },
    ]);
    render();

    expect(await screen.findByText("Launch review")).toBeInTheDocument();
    expect(screen.getByText("Risk board")).toBeInTheDocument();
  });

  it("marks the active nav item with the current route", async () => {
    mockBoards([]);
    render("/workforce/analytics", "/workforce/analytics");

    // Standalone `bg-muted`, not the `hover:bg-muted` every inactive link
    // carries — matching loosely would pass for both and assert nothing.
    const isActive = (el: Element) => /(^|\s)bg-muted(\s|$)/.test(el.className);

    const insights = (await screen.findByText(/insights/i)).closest("a")!;
    // Active styling is how the user knows where they are; both links exist on
    // every page, so only the class distinguishes them.
    expect(isActive(insights)).toBe(true);

    expect(isActive(screen.getByTestId("workforce-home-link"))).toBe(false);
  });

  it("hides labels but keeps the links when collapsed", async () => {
    mockBoards([]);
    render("/workforce", "/workforce", true);

    await waitFor(() =>
      expect(
        document.querySelector('a[href="/workforce/analytics"]'),
      ).toBeInTheDocument(),
    );
    // Collapsed rail shows icons only, so the visible text is gone while the
    // navigation target must remain reachable.
    // Icon mode: the controls keep their names.
    expect(screen.queryByText("New chat")).toBeNull();
    expect(screen.getByRole("link", { name: "New chat" })).toBeInTheDocument();
    expect(screen.getByRole("link", { name: "New agent team" })).toHaveAttribute("href", "/workforce/new");
  });

  it("renders a close button instead of the collapse toggle when onClose is given", async () => {
    // The tablet drawer passes onClose; the desktop rail passes only onToggle.
    mockBoards([]);
    const onClose = vi.fn();
    renderPage(
      "/workforce",
      <WorkforceSidebar collapsed={false} onToggle={() => {}} onClose={onClose} />,
      "/workforce",
    );

    fireEvent.click(await screen.findByRole("button", { name: /close sidebar/i }));
    expect(onClose).toHaveBeenCalled();
    expect(screen.queryByRole("button", { name: /toggle sidebar/i })).toBeNull();
  });

  it("calls onToggle from the collapse control", async () => {
    mockBoards([]);
    const onToggle = vi.fn();
    renderPage(
      "/workforce",
      <WorkforceSidebar collapsed={false} onToggle={onToggle} />,
      "/workforce",
    );

    fireEvent.click(await screen.findByRole("button", { name: /toggle sidebar/i }));
    expect(onToggle).toHaveBeenCalled();
  });

  it("still renders its navigation when the board list fails to load", async () => {
    server.use(
      http.get("*/groupstore/groups/descriptors", () =>
        HttpResponse.json({ message: "boom" }, { status: 500 }),
      ),
    );
    render();

    // Losing the board list must not take the whole shell down with it.
    expect(await screen.findByTestId("workforce-home-link")).toBeInTheDocument();
    expect(screen.getByText(/insights/i)).toBeInTheDocument();
  });
});

describe("WorkforceSidebar — agent roster", () => {
  // The roster named agents by their internal name; the designer's "Name the
  // chat shows" (appearance.displayName) appeared only on Home's cards.
  it("lists an agent under its display name", async () => {
    server.use(
      http.get("*/catalog/agents", () =>
        HttpResponse.json([
          { agentId: "agent-ava", version: 1, name: "support-bot-v3", appearance: { displayName: "Ava" } },
        ]),
      ),
      http.get("*/catalog/groups", () => HttpResponse.json([])),
    );
    renderAs(["eddi-user"], "/workforce", [["/workforce", <WorkforceSidebar collapsed={false} onToggle={() => {}} />]]);
    const row = await screen.findByTestId("sidebar-agent-agent-ava");
    expect(row).toHaveTextContent("Ava");
    expect(row).not.toHaveTextContent("support-bot-v3");
  });
});

describe("WorkforceSidebar — order and roles", () => {
  beforeEach(() => localStorage.clear());

  const follows = (a: Element, b: Element) =>
    Boolean(a.compareDocumentPosition(b) & Node.DOCUMENT_POSITION_FOLLOWING);

  function mockAgents(count: number) {
    server.use(
      http.get("*/catalog/agents", () =>
        HttpResponse.json(
          Array.from({ length: count }, (_, i) => ({ agentId: `agent-${i}`, version: 1, name: `Agent ${i}` })),
        ),
      ),
      http.get("*/catalog/groups", () =>
        HttpResponse.json([{ groupId: "g1", version: 1, name: "Risk team", members: [] }]),
      ),
    );
  }

  const asRole = (roles: string[], collapsed = false) =>
    renderAs(roles, "/workforce", [["/workforce", <WorkforceSidebar collapsed={collapsed} onToggle={() => {}} />]]);

  it("goes New chat, Home, conversations, agents, teams, then the person's own things", async () => {
    mockAgents(2);
    asRole(["eddi-user"]);
    const order = [
      screen.getByTestId("workforce-new-chat"),
      screen.getByTestId("workforce-home-link"),
      await screen.findByTestId("workforce-sessions"),
      await screen.findByTestId("workforce-sidebar-agents"),
      await screen.findByTestId("workforce-sidebar-teams"),
      screen.getByTestId("workforce-documents-link"),
      screen.getByTestId("workforce-memory-link"),
      screen.getByTestId("workforce-theme-toggle"),
    ];
    order.slice(1).forEach((el, i) => expect(follows(order[i]!, el)).toBe(true));
    expect(screen.getByTestId("workforce-theme-toggle")).toHaveTextContent("Theme: ");
  });

  it("gives an end user New chat and no author controls", async () => {
    mockAgents(1);
    asRole(["eddi-user"]);
    await screen.findByTestId("workforce-sidebar-teams");
    const newChat = screen.getByTestId("workforce-new-chat");
    expect(newChat).toHaveAttribute("href", "/workforce");
    expect(newChat).toHaveAccessibleName("New chat");
    expect(screen.queryByTestId("workforce-new-team")).toBeNull();
    expect(screen.queryByTestId("workforce-insights-link")).toBeNull();
  });

  it("gives an author the new-team control beside the teams heading and Insights in the footer", async () => {
    mockBoards([]);
    asRole(["eddi-editor"]);
    const add = await screen.findByTestId("workforce-new-team");
    expect(add).toHaveAccessibleName("New agent team");
    expect(screen.getByTestId("workforce-sidebar-teams")).toContainElement(add);
    expect(follows(screen.getByTestId("workforce-memory-link"), screen.getByTestId("workforce-insights-link"))).toBe(true);
  });

  it("hands New chat to Home in router state, to focus the composer", async () => {
    mockBoards([]);
    const onNewChat = vi.fn();
    renderPage(
      "/workforce/analytics",
      <WorkforceSidebar collapsed={false} onToggle={() => {}} onNewChat={onNewChat} />,
      "/workforce/analytics",
    );
    fireEvent.click(screen.getByTestId("workforce-new-chat"));
    expect(onNewChat).toHaveBeenCalled();
  });

  it("lists ten agents until asked for all of them, and folds the section away", async () => {
    mockAgents(13);
    asRole(["eddi-user"]);
    const agents = await screen.findByTestId("workforce-sidebar-agents");
    expect(within(agents).getAllByTestId(/^sidebar-agent-/)).toHaveLength(10);
    fireEvent.click(screen.getByTestId("workforce-agents-show-all"));
    expect(within(agents).getAllByTestId(/^sidebar-agent-/)).toHaveLength(13);
    fireEvent.click(screen.getByTestId("workforce-agents-toggle"));
    expect(screen.queryByTestId("sidebar-agent-agent-0")).toBeNull();
    expect(screen.getByTestId("workforce-agents-toggle")).toHaveAttribute("aria-expanded", "false");
  });
});
