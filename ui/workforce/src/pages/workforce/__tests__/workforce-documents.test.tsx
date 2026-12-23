import { beforeEach, describe, expect, it, vi } from "vitest";
import { screen, waitFor, within } from "@testing-library/react";
import { http, HttpResponse } from "msw";
import { toast } from "sonner";
import { renderAs, renderWithProviders, userEvent } from "@eddi/app-kit/test/test-utils";
import { server } from "@eddi/app-kit/test/mocks/server";
import { resetDocumentLibraryMock } from "@eddi/app-kit/test/mocks/document-library-handlers";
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

const row = async (title: string) => (await screen.findByText(title)).closest("li")!;

describe("Workforce: Documents", () => {
  beforeEach(() => {
    vi.clearAllMocks();
    resetDocumentLibraryMock();
  });

  it("lists the person's documents and says who can see each", async () => {
    asUser();
    const own = await row("Annual Report 2025");
    await waitFor(() => expect(within(own).getByTestId("library-visibility")).toHaveTextContent(/^Only you, through the agent /));
    expect(within(await row("Travel policy")).getByTestId("library-visibility")).toHaveTextContent("Only you, through all your agents");
    expect(within(await row("Travel policy")).getByText("Being read")).toBeInTheDocument();
    expect(screen.getByTestId("library-audience")).toHaveTextContent("Only you can see these documents.");
    // Workspaces are off in the default mock: no team is offered.
    expect(screen.queryByTestId("library-spaces")).not.toBeInTheDocument();
    expect(screen.queryByText("Old draft")).not.toBeInTheDocument();
  });

  it("filters by scope and by title", async () => {
    const user = userEvent.setup();
    asUser();
    await row("Annual Report 2025");
    await user.selectOptions(screen.getByTestId("library-scope"), "global");
    await waitFor(() => expect(screen.queryByText("Annual Report 2025")).not.toBeInTheDocument());
    expect(await screen.findByText("Travel policy")).toBeInTheDocument();
    await user.type(screen.getByTestId("library-search"), "nothing like it");
    expect(await screen.findByText("No document matches.")).toBeInTheDocument();
  });

  it("shows the details of a document, and that a personal one cannot move to a team", async () => {
    withTeams();
    const user = userEvent.setup();
    asUser();
    await user.click(await screen.findByText("Annual Report 2025"));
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
    await user.click(within(await row("Travel policy")).getByTestId("library-remove"));
    expect(screen.getByText("Remove this document?")).toBeInTheDocument();
    await user.click(screen.getByTestId("alert-dialog-confirm"));
    await waitFor(() => expect(toast.success).toHaveBeenCalledWith("Removed “Travel policy”"));
    await waitFor(() => expect(screen.queryByText("Travel policy")).not.toBeInTheDocument());

    await user.click(screen.getByTestId("library-view-removed"));
    const removed = await row("Travel policy");
    expect(removed).toHaveTextContent(/deleted for good on/);
    expect(screen.queryByText("Annual Report 2025")).not.toBeInTheDocument();
    await user.click(within(removed).getByTestId("library-restore"));
    await waitFor(() => expect(toast.success).toHaveBeenCalledWith("Restored “Travel policy”"));
    await waitFor(() => expect(screen.queryByText("Travel policy")).not.toBeInTheDocument());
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
    await user.click(within(await row("Annual Report 2025")).getByTestId("library-download"));
    await waitFor(() => expect(name).toBe("Annual Report 2025"));
    click.mockRestore();
    vi.unstubAllGlobals();
  });

  it("shows a team's documents with who added them", async () => {
    withTeams();
    const user = userEvent.setup();
    asUser();
    await user.click(await screen.findByRole("button", { name: "engineering" }));
    const doc = await row("Network diagram");
    expect(within(doc).getByTestId("library-visibility")).toHaveTextContent("Everyone in engineering and administrators");
    expect(doc).toHaveTextContent("added by Bob Builder");
    expect(screen.getByTestId("library-audience")).toHaveTextContent("Everyone in engineering and administrators can see and download these documents.");
    expect(screen.queryByTestId("library-scope")).not.toBeInTheDocument();
  });

  it("explains a refused removal of somebody else's team document", async () => {
    withTeams();
    const user = userEvent.setup();
    asUser("/workforce/documents?team=team%3Aengineering");
    await user.click(within(await row("Network diagram")).getByTestId("library-remove"));
    expect(screen.getByText(/Only the person who added it or an administrator/)).toBeInTheDocument();
    await user.click(screen.getByTestId("alert-dialog-confirm"));
    await waitFor(() => expect(toast.error).toHaveBeenCalledWith(expect.stringMatching(/only the person who added the document/)));
    expect(await screen.findByText("Network diagram")).toBeInTheDocument();
  });

  it("moves a team document to another of the person's teams and says what changes", async () => {
    withTeams();
    const user = userEvent.setup();
    asUser("/workforce/documents?team=team%3Aengineering");
    await user.click(await screen.findByText("Onboarding handbook"));
    await user.click(screen.getByTestId("library-move"));
    const dialog = await screen.findByTestId("library-move-dialog");
    // Only the teams the person is in, never the current one, and no search over all teams.
    expect(within(dialog).getAllByRole("radio")).toHaveLength(1);
    expect(within(dialog).queryByRole("searchbox")).not.toBeInTheDocument();
    await user.click(within(dialog).getByRole("radio", { name: "sales" }));
    expect(within(dialog).getByTestId("library-move-effect")).toHaveTextContent("Everyone in sales and administrators will see it. engineering will no longer see it, but chats that already opened it can still read it.");
    await user.click(within(dialog).getByRole("button", { name: "Move" }));
    await waitFor(() => expect(toast.success).toHaveBeenCalledWith("Moved “Onboarding handbook” to sales"));
    await waitFor(() => expect(screen.queryByText("Onboarding handbook")).not.toBeInTheDocument());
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
    expect(await screen.findByText("Annual Report 2025")).toBeInTheDocument();
    await waitFor(() => expect(asked).toBe(true));
    await new Promise((resolve) => setTimeout(resolve, 50));
    expect(screen.queryByTestId("library-spaces")).not.toBeInTheDocument();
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
    expect(within(dialog).getByRole("radio", { name: "Everyone in engineering and administrators" })).toBeChecked();
    const title = within(dialog).getByLabelText("Title");
    await user.clear(title);
    await user.type(title, "Quarterly plan");
    await user.click(within(dialog).getByTestId("save-to-library-submit"));
    expect(await screen.findByText("Quarterly plan")).toBeInTheDocument();
    expect(sent).toEqual({ conversationId: expect.any(String), storageRef: "attachment-1", title: "Quarterly plan", team: "team:engineering" });
    server.events.removeAllListeners();
  });
});
