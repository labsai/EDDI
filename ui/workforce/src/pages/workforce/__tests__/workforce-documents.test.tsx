import { beforeEach, describe, expect, it, vi } from "vitest";
import { act, screen, waitFor, within } from "@testing-library/react";
import { http, HttpResponse } from "msw";
import { toast } from "sonner";
import { renderAs, renderWithProviders, userEvent } from "@eddi/app-kit/test/test-utils";
import { server } from "@eddi/app-kit/test/mocks/server";
import { resetDocumentLibraryMock } from "@eddi/app-kit/test/mocks/document-library-handlers";
import { workforceKeys } from "@eddi/app-kit/lib/query-keys";
import { WorkforceDocuments } from "@/pages/workforce/workforce-documents";

vi.mock("sonner", () => ({
  toast: { success: vi.fn(), error: vi.fn(), warning: vi.fn(), info: vi.fn() },
}));

const ROUTES: Array<[string, React.ReactElement]> = [["/workforce/documents", <WorkforceDocuments key="d" />]];
const asUser = (path = "/workforce/documents") => renderAs(["eddi-user"], path, ROUTES);

function withTeams() {
  server.use(
    http.get("*/workspaces", () =>
      HttpResponse.json({
        enabled: true,
        principal: "alice",
        defaultSpace: "user:alice",
        spaces: [
          { id: "user:alice", kind: "personal", label: "alice" },
          { id: "team:engineering", kind: "team", label: "engineering" },
          { id: "team:sales", kind: "team", label: "sales" },
        ],
        seesEverything: false,
      }),
    ),
  );
}

const row = (ref: string) => screen.findByTestId(`library-row-${ref}`);
const noRow = (ref: string) => expect(screen.queryByTestId(`library-row-${ref}`)).not.toBeInTheDocument();

describe("Workforce: Documents", () => {
  beforeEach(() => {
    vi.clearAllMocks();
    resetDocumentLibraryMock();
  });

  it("lists the person's documents and says who can see each", async () => {
    asUser();
    const own = await row("lib-annual");
    await waitFor(() => expect(within(own).getByTestId("library-visibility")).toHaveTextContent(/^Only you, through the agent /));
    expect(within(await row("lib-travel")).getByTestId("library-visibility")).toHaveTextContent("Only you, through all your agents");
    expect(within(await row("lib-travel")).getByText("Being read")).toBeInTheDocument();
    expect(screen.getByTestId("library-audience")).toHaveTextContent("Only you can see these documents.");
    // Workspaces are off in the default mock: no team is offered.
    expect(screen.queryByTestId("library-spaces")).not.toBeInTheDocument();
    noRow("lib-old-draft");
  });

  it("filters by scope and by title", async () => {
    const user = userEvent.setup();
    asUser();
    await row("lib-annual");
    await user.selectOptions(screen.getByTestId("library-scope"), "global");
    await waitFor(() => noRow("lib-annual"));
    expect(await row("lib-travel")).toBeInTheDocument();
    await user.type(screen.getByTestId("library-search"), "nothing like it");
    expect(await screen.findByText("No document matches.")).toBeInTheDocument();
  });

  it("shows the details of a document, and that a personal one cannot move to a team", async () => {
    withTeams();
    const user = userEvent.setup();
    asUser();
    await user.click(within(await row("lib-annual")).getByTestId("library-open"));
    const dialog = await screen.findByTestId("library-document-dialog");
    // Not removed: the date is a retention that every opening extends, not a deletion.
    expect(within(dialog).getByText(/The time starts again whenever an agent opens it/)).toBeInTheDocument();
    expect(within(dialog).queryByText("Deleted for good on")).not.toBeInTheDocument();
    expect(within(dialog).getByText("mine/annual-report-2025")).toBeInTheDocument();
    expect(within(dialog).getByText("84")).toBeInTheDocument();
    expect(within(dialog).getByText("Read completely")).toBeInTheDocument();
    expect(await within(dialog).findByText(/cannot be moved to a team/)).toBeInTheDocument();
    expect(within(dialog).queryByTestId("library-move")).not.toBeInTheDocument();
  });

  it("removes a document after asking, and restores it from Removed", async () => {
    const user = userEvent.setup();
    asUser();
    await user.click(within(await row("lib-travel")).getByTestId("library-remove"));
    expect(screen.getByText("Remove this document?")).toBeInTheDocument();
    await user.click(screen.getByTestId("alert-dialog-confirm"));
    await waitFor(() => expect(toast.success).toHaveBeenCalledWith("Removed “Travel policy”"));
    await waitFor(() => noRow("lib-travel"));

    await user.click(screen.getByTestId("library-view-removed"));
    const removed = await row("lib-travel");
    expect(removed).toHaveTextContent(/deleted for good on/);
    noRow("lib-annual");
    await user.click(within(removed).getByTestId("library-restore"));
    await waitFor(() => expect(toast.success).toHaveBeenCalledWith("Restored “Travel policy”"));
    await waitFor(() => noRow("lib-travel"));
  });

  it("downloads under the name the server gives", async () => {
    const user = userEvent.setup();
    const createObjectURL = vi.fn(() => "blob:x");
    vi.stubGlobal("URL", Object.assign(URL, { createObjectURL, revokeObjectURL: vi.fn() }));
    let name = "";
    const click = vi.spyOn(HTMLAnchorElement.prototype, "click").mockImplementation(function (this: HTMLAnchorElement) {
      name = this.download;
    });
    asUser();
    await user.click(within(await row("lib-annual")).getByTestId("library-download"));
    await waitFor(() => expect(name).toBe("Annual Report 2025"));
    click.mockRestore();
    vi.unstubAllGlobals();
  });

  it("shows a team's documents with who added them", async () => {
    withTeams();
    const user = userEvent.setup();
    asUser();
    await user.click(await screen.findByTestId("library-space-team:engineering"));
    const doc = await row("lib-diagram");
    expect(within(doc).getByTestId("library-visibility")).toHaveTextContent("Everyone in engineering and administrators");
    expect(doc).toHaveTextContent("added by Bob Builder");
    expect(screen.getByTestId("library-audience")).toHaveTextContent("Everyone in engineering and administrators can see and download these documents.");
    expect(screen.queryByTestId("library-scope")).not.toBeInTheDocument();
  });

  it("explains a refused removal of somebody else's team document", async () => {
    withTeams();
    const user = userEvent.setup();
    asUser("/workforce/documents?team=team%3Aengineering");
    await user.click(within(await row("lib-diagram")).getByTestId("library-remove"));
    expect(screen.getByText(/Only the person who added it or an administrator/)).toBeInTheDocument();
    await user.click(screen.getByTestId("alert-dialog-confirm"));
    await waitFor(() => expect(toast.error).toHaveBeenCalledWith(expect.stringMatching(/only the person who added the document/)));
    expect(await row("lib-diagram")).toBeInTheDocument();
  });

  it("moves a team document to another of the person's teams and says what changes", async () => {
    withTeams();
    const user = userEvent.setup();
    asUser("/workforce/documents?team=team%3Aengineering");
    await user.click(within(await row("lib-handbook")).getByTestId("library-open"));
    await user.click(screen.getByTestId("library-move"));
    const dialog = await screen.findByTestId("library-move-dialog");
    // Only the teams the person is in, never the current one, and no search over all teams.
    expect(within(dialog).getAllByRole("radio")).toHaveLength(1);
    expect(within(dialog).queryByRole("searchbox")).not.toBeInTheDocument();
    await user.click(within(dialog).getByTestId("library-move-target-team:sales"));
    expect(within(dialog).getByTestId("library-move-effect")).toHaveTextContent("Everyone in sales and administrators will see it. engineering will no longer see it, but chats that already opened it can still read it.");
    await user.click(within(dialog).getByTestId("library-move-submit"));
    await waitFor(() => expect(toast.success).toHaveBeenCalledWith("Moved “Onboarding handbook” to sales"));
    await waitFor(() => noRow("lib-handbook"));
  });

  it("offers no team while team libraries are off, though the person is in two", async () => {
    withTeams();
    let asked = false;
    server.use(
      http.get("*/documentlibrary/documents", ({ request }) => {
        if (!new URL(request.url).searchParams.get("team")) return undefined;
        asked = true;
        return HttpResponse.json({ error: "Not found", code: "NOT_FOUND" }, { status: 404 });
      }),
    );
    asUser();
    expect(await row("lib-annual")).toBeInTheDocument();
    await waitFor(() => expect(asked).toBe(true));
    await new Promise((resolve) => setTimeout(resolve, 50));
    expect(screen.queryByTestId("library-spaces")).not.toBeInTheDocument();
  });

  it("asks the next team when the first one refuses, before concluding libraries are off", async () => {
    withTeams();
    server.use(
      http.get("*/documentlibrary/documents", ({ request }) => {
        if (new URL(request.url).searchParams.get("team") !== "team:engineering") return undefined;
        return HttpResponse.json({ error: "Not found", code: "NOT_FOUND" }, { status: 404 });
      }),
    );
    asUser();
    expect(await screen.findByTestId("library-space-team:sales")).toBeInTheDocument();
  });

  it("tracks each pending download on its own", async () => {
    const user = userEvent.setup();
    const releases = new Map<string, () => void>();
    let requests = 0;
    server.use(
      http.get("*/documentlibrary/documents/:ref/content", async ({ params }) => {
        requests++;
        await new Promise<void>((resolve) => releases.set(String(params.ref), resolve));
        return HttpResponse.json({ error: "x", code: "UNAVAILABLE" }, { status: 503 });
      }),
    );
    asUser();
    const first = within(await row("lib-annual")).getByTestId("library-download");
    const second = within(await row("lib-travel")).getByTestId("library-download");
    await user.click(first);
    await user.click(second);
    expect(first).toBeDisabled();
    expect(second).toBeDisabled();
    await waitFor(() => expect(releases.size).toBe(2));
    releases.get("lib-travel")!();
    await waitFor(() => expect(second).toBeEnabled());
    expect(first).toBeDisabled();
    expect(requests).toBe(2);
    releases.get("lib-annual")!();
    await waitFor(() => expect(first).toBeEnabled());
  });

  it("leaves another document's details open when a restore finishes", async () => {
    const user = userEvent.setup();
    let release = () => {};
    const held = new Promise<void>((resolve) => (release = resolve));
    server.use(
      http.post("*/documentlibrary/documents/:ref/restore", async () => {
        await held;
        return undefined;
      }),
    );
    asUser();
    await user.click(within(await row("lib-travel")).getByTestId("library-remove"));
    await user.click(screen.getByTestId("alert-dialog-confirm"));
    await waitFor(() => noRow("lib-travel"));
    await user.click(screen.getByTestId("library-view-removed"));
    await user.click(within(await row("lib-travel")).getByTestId("library-restore"));
    await user.click(within(await row("lib-old-draft")).getByTestId("library-open"));
    await screen.findByTestId("library-document-dialog");
    release();
    await waitFor(() => expect(toast.success).toHaveBeenCalledWith("Restored “Travel policy”"));
    expect(screen.getByTestId("library-document-dialog")).toBeInTheDocument();
  });

  it("returns focus to the search when the Move dialog is closed", async () => {
    withTeams();
    const user = userEvent.setup();
    asUser("/workforce/documents?team=team%3Aengineering");
    await user.click(within(await row("lib-handbook")).getByTestId("library-open"));
    await user.click(screen.getByTestId("library-move"));
    await screen.findByTestId("library-move-dialog");
    await user.keyboard("{Escape}");
    await waitFor(() => expect(screen.getByTestId("library-search")).toHaveFocus());
  });

  it("cannot dismiss the Move dialog while the move is pending", async () => {
    withTeams();
    const user = userEvent.setup();
    let release = () => {};
    const held = new Promise<void>((resolve) => (release = resolve));
    server.use(
      http.put("*/documentlibrary/documents/:ref/space", async () => {
        await held;
        return undefined;
      }),
    );
    asUser("/workforce/documents?team=team%3Aengineering");
    await user.click(within(await row("lib-handbook")).getByTestId("library-open"));
    await user.click(screen.getByTestId("library-move"));
    await user.click(await screen.findByTestId("library-move-target-team:sales"));
    await user.click(screen.getByTestId("library-move-submit"));
    await waitFor(() => expect(screen.getByTestId("library-move-cancel")).toBeDisabled());
    await user.keyboard("{Escape}");
    expect(screen.getByTestId("library-move-dialog")).toBeInTheDocument();
    release();
    await waitFor(() => expect(toast.success).toHaveBeenCalledWith("Moved “Onboarding handbook” to sales"));
    expect(screen.queryByTestId("library-move-dialog")).not.toBeInTheDocument();
  });

  it("reaches chats older than the newest 100 when adding a document", async () => {
    const user = userEvent.setup();
    const chat = (n: number) => ({
      resource: `eddi://ai.labs.conversation/conversationstore/conversations/chat${n}?version=1`,
      name: "",
      title: `Chat number ${n}`,
      agentId: "agent1",
      createdOn: Date.now() - n * 1000,
      lastModifiedOn: Date.now() - n * 1000,
    });
    server.use(
      http.get("*/conversationstore/conversations", ({ request }) => {
        const index = Number(new URL(request.url).searchParams.get("index"));
        return HttpResponse.json(index === 0 ? Array.from({ length: 100 }, (_, i) => chat(i)) : index === 1 ? [chat(100)] : []);
      }),
    );
    asUser();
    await user.click(await screen.findByTestId("library-add"));
    expect(await screen.findByTestId("add-document-partial")).toBeInTheDocument();
    expect(screen.getAllByTestId("add-document-chat")).toHaveLength(100);
    await user.click(screen.getByTestId("add-document-older"));
    await waitFor(() => expect(screen.getAllByTestId("add-document-chat")).toHaveLength(101));
    expect(screen.queryByTestId("add-document-partial")).not.toBeInTheDocument();
  });

  it("offers no page the server refuses, and still says the list ends early", async () => {
    const user = userEvent.setup();
    const page = Array.from({ length: 100 }, (_, n) => ({
      resource: `eddi://ai.labs.conversation/conversationstore/conversations/chat${n}?version=1`,
      name: "",
      title: `Chat number ${n}`,
      agentId: "agent1",
      createdOn: Date.now(),
      lastModifiedOn: Date.now(),
    }));
    server.use(http.get("*/conversationstore/conversations", () => HttpResponse.json(page)));
    const { queryClient } = asUser();
    await user.click(await screen.findByTestId("library-add"));
    expect(await screen.findByTestId("add-document-older")).toBeInTheDocument();
    const load = (pages: number) =>
      act(() => {
        queryClient.setQueryData([...workforceKeys.chats, "pages"], {
          pages: Array.from({ length: pages }, () => page),
          pageParams: Array.from({ length: pages }, (_, n) => n),
        });
      });
    // index 100 starts at 10,000, the deepest the server serves; index 101 is refused.
    load(100);
    await waitFor(() => expect(screen.getByTestId("add-document-older")).toBeInTheDocument());
    load(101);
    await waitFor(() => expect(screen.queryByTestId("add-document-older")).not.toBeInTheDocument());
    expect(screen.getByTestId("add-document-partial")).toBeInTheDocument();
  });

  it("says why a team's documents cannot be opened", async () => {
    withTeams();
    asUser("/workforce/documents?team=team%3Aold-team");
    expect(await screen.findByTestId("library-error")).toHaveTextContent("The documents of old-team are not available.");
  });

  it("offers no way to add a document when there is no library", async () => {
    server.use(http.get("*/documentlibrary/documents", () => HttpResponse.json({ error: "Not found.", code: "NOT_FOUND" }, { status: 404 })));
    renderWithProviders(<WorkforceDocuments />);
    expect(await screen.findByTestId("library-error")).toHaveTextContent("needs a signed-in account");
    expect(screen.queryByTestId("library-add")).not.toBeInTheDocument();
    // An answer, not a failure: asking again would get it again.
    expect(screen.queryByRole("button", { name: "Try again" })).not.toBeInTheDocument();
  });

  it("adds a file of one of the person's chats to the team that is open", async () => {
    withTeams();
    const user = userEvent.setup();
    let sent: unknown;
    server.events.on("request:start", async ({ request }) => {
      if (request.method === "POST" && request.url.endsWith("/documentlibrary/documents")) sent = await request.clone().json();
    });
    asUser("/workforce/documents?team=team%3Aengineering");
    await user.click(await screen.findByTestId("library-add"));
    await user.click((await screen.findAllByTestId("add-document-chat"))[0]!);
    await user.click(await screen.findByTestId("conversation-file-save"));
    const dialog = await screen.findByTestId("save-to-library-dialog");
    expect(within(dialog).getByTestId("save-to-library-choice-team:engineering")).toBeChecked();
    const title = within(dialog).getByTestId("save-to-library-title");
    await user.clear(title);
    await user.type(title, "Quarterly plan");
    await user.click(within(dialog).getByTestId("save-to-library-submit"));
    expect(await screen.findByText("Quarterly plan")).toBeInTheDocument();
    expect(sent).toEqual({ conversationId: expect.any(String), storageRef: "attachment-1", title: "Quarterly plan", team: "team:engineering" });
    server.events.removeAllListeners();
  });
});
