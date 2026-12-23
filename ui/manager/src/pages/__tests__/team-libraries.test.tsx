import { beforeEach, describe, expect, it, vi } from "vitest";
import { act, screen, waitFor, within } from "@testing-library/react";
import type { QueryClient } from "@tanstack/react-query";
import { documentLibraryKeys } from "@eddi/app-kit/hooks/use-document-library";
import { http, HttpResponse } from "msw";
import { toast } from "sonner";
import { renderAs, userEvent } from "@eddi/app-kit/test/test-utils";
import { server } from "@eddi/app-kit/test/mocks/server";
import { resetDocumentLibraryMock } from "@eddi/app-kit/test/mocks/document-library-handlers";
import { TeamLibrariesPage } from "@/pages/team-libraries";

vi.mock("sonner", () => ({
  toast: { success: vi.fn(), error: vi.fn(), warning: vi.fn(), info: vi.fn() },
}));

const PATH = "/manage/team-libraries";
const ROUTES: Array<[string, React.ReactElement]> = [[PATH, <TeamLibrariesPage key="t" />]];
const open = (role: string, path = PATH) => renderAs([role], path, ROUTES);

function workspaces(teams: string[], enabled = true) {
  server.use(
    http.get("*/workspaces", () =>
      HttpResponse.json({
        enabled,
        principal: "alice",
        defaultSpace: "user:alice",
        spaces: [
          { id: "user:alice", kind: "personal", label: "alice" },
          ...teams.map((label) => ({ id: `team:${label}`, kind: "team", label })),
        ],
        seesEverything: false,
      }),
    ),
  );
}

/** Records the settings the page sends, and answers as the server would. */
function captureSettings(stored: Record<string, unknown> = {}, operator: Record<string, unknown> = {}) {
  const sent: Record<string, unknown>[] = [];
  const max = { maxDocuments: 200, maxTotalBytes: 5_368_709_120, retentionDays: 365, allowExternalShare: true, maxConcurrentJobs: 2, ...operator };
  const view = (settings: Record<string, unknown>) => ({ settings, effective: max, operatorMaximum: max });
  server.use(
    http.get("*/documentlibrary/teams/:spaceId+/settings", () =>
      HttpResponse.json(view({ spaceId: "team:engineering", allowExternalShare: false, ...stored })),
    ),
    http.put("*/documentlibrary/teams/:spaceId+/settings", async ({ request }) => {
      const body = (await request.json()) as Record<string, unknown>;
      sent.push(body);
      return HttpResponse.json(view(body));
    }),
  );
  return sent;
}

describe("Manager: Team libraries", () => {
  beforeEach(() => {
    vi.clearAllMocks();
    resetDocumentLibraryMock();
  });

  it("explains how to turn it on when workspaces are off", async () => {
    workspaces([], false);
    open("eddi-admin");
    expect(await screen.findByTestId("team-libraries-off")).toHaveTextContent("eddi.documents.team-library.enabled=true");
    expect(screen.queryByTestId("team-library-settings")).not.toBeInTheDocument();
  });

  it("gives an editor their teams' documents, without settings or the search for other teams", async () => {
    workspaces(["engineering", "sales"]);
    const user = userEvent.setup();
    let asked = 0;
    server.use(
      http.get("*/documentlibrary/teams/:spaceId+/settings", () => {
        asked++;
        return HttpResponse.json({}, { status: 404 });
      }),
    );
    open("eddi-editor");
    expect(await screen.findByText("Onboarding handbook")).toBeInTheDocument();
    expect(screen.queryByTestId("team-library-settings")).not.toBeInTheDocument();
    expect(screen.queryByTestId("team-library-search")).not.toBeInTheDocument();
    await user.click(screen.getByTestId("team-library-team:sales"));
    await waitFor(() => expect(screen.queryByText("Onboarding handbook")).not.toBeInTheDocument());
    expect(screen.getByTestId("team-library-team:sales")).toHaveAttribute("aria-pressed", "true");
    expect(asked).toBe(0);
  });

  it("lets an administrator find a team they are not in and open its library", async () => {
    workspaces([]);
    const user = userEvent.setup();
    server.use(
      http.get("*/workspaces/directory", () =>
        HttpResponse.json([
          { subject: "team:engineering", kind: "team", label: "engineering" },
          { subject: "user:enno", kind: "personal", label: "enno" },
        ]),
      ),
    );
    open("eddi-admin");
    await user.type(await screen.findByTestId("team-library-search"), "en");
    await user.click(await screen.findByTestId("team-library-team:engineering"));
    expect(screen.queryByText("enno")).not.toBeInTheDocument();
    expect(await screen.findByText("Network diagram")).toBeInTheDocument();
    expect(await screen.findByTestId("team-library-maxDocuments")).toBeInTheDocument();
  });

  it("saves what was changed, keeps unknown fields and sends null for an emptied one", async () => {
    workspaces(["engineering"]);
    const user = userEvent.setup();
    const sent = captureSettings({ maxDocuments: 50, maxTotalBytes: 2_147_483_648, orphanGraceDays: 9 });
    open("eddi-admin");
    const docs = await screen.findByTestId("team-library-maxDocuments");
    expect(docs).toHaveValue(50);
    expect(screen.getByTestId("team-library-maxTotalBytes")).toHaveValue(2);
    expect(screen.getByTestId("team-library-unit")).toHaveValue("GB");
    expect(screen.getByTestId("team-library-save")).toBeDisabled();

    await user.clear(docs);
    await user.selectOptions(screen.getByTestId("team-library-unit"), "MB");
    await user.type(screen.getByTestId("team-library-retentionDays"), "90");
    await user.click(screen.getByTestId("team-library-share"));
    await user.click(screen.getByTestId("team-library-save"));
    await waitFor(() => expect(sent).toHaveLength(1));
    expect(sent[0]).toEqual({
      spaceId: "team:engineering",
      maxDocuments: null,
      maxTotalBytes: 2_097_152,
      retentionDays: 90,
      // maxConcurrentJobs was not stored and not edited: left out, which is the operator's value.
      allowExternalShare: true,
      orphanGraceDays: 9,
    });
    await waitFor(() => expect(toast.success).toHaveBeenCalledWith("Limits saved"));
  });

  /** The stored settings, which another administrator can change under the open form. */
  function changingServer(stored: Record<string, unknown>) {
    const state = { stored: { spaceId: "team:engineering", allowExternalShare: true, ...stored } as Record<string, unknown>, fail: false };
    const sent: Record<string, unknown>[] = [];
    const max = { maxDocuments: 200, maxTotalBytes: 5_368_709_120, retentionDays: 365, allowExternalShare: true, maxConcurrentJobs: 2 };
    const view = () => ({ settings: state.stored, effective: max, operatorMaximum: max });
    server.use(
      http.get("*/documentlibrary/teams/:spaceId+/settings", () =>
        state.fail ? HttpResponse.json({ error: "Store down." }, { status: 500 }) : HttpResponse.json(view()),
      ),
      http.put("*/documentlibrary/teams/:spaceId+/settings", async ({ request }) => {
        state.stored = (await request.json()) as Record<string, unknown>;
        sent.push(state.stored);
        return HttpResponse.json(view());
      }),
    );
    return { state, sent };
  }

  const refresh = (queryClient: QueryClient) =>
    act(() => queryClient.refetchQueries({ queryKey: documentLibraryKeys.settings("team:engineering") }));

  it("lets untouched fields follow a refresh and keeps edited ones", async () => {
    workspaces(["engineering"]);
    const user = userEvent.setup();
    const { state } = changingServer({ maxDocuments: 50, retentionDays: 30 });
    const { queryClient } = open("eddi-admin");
    await user.clear(await screen.findByTestId("team-library-retentionDays"));
    await user.type(screen.getByTestId("team-library-retentionDays"), "60");
    state.stored = { ...state.stored, maxDocuments: 75, allowExternalShare: false };
    await refresh(queryClient);
    await waitFor(() => expect(screen.getByTestId("team-library-maxDocuments")).toHaveValue(75));
    expect(screen.getByTestId("team-library-share")).not.toBeChecked();
    expect(screen.getByTestId("team-library-retentionDays")).toHaveValue(60);
  });

  it("sends the latest stored values for everything the person did not edit", async () => {
    workspaces(["engineering"]);
    const user = userEvent.setup();
    const { state, sent } = changingServer({ maxDocuments: 50 });
    open("eddi-admin");
    await user.type(await screen.findByTestId("team-library-retentionDays"), "90");
    state.stored = { ...state.stored, maxDocuments: 75, allowExternalShare: false };
    await user.click(screen.getByTestId("team-library-save"));
    await waitFor(() => expect(sent).toHaveLength(1));
    expect(sent[0]).toMatchObject({ maxDocuments: 75, allowExternalShare: false, retentionDays: 90 });
  });

  it("says so instead of overwriting a field someone else changed meanwhile", async () => {
    workspaces(["engineering"]);
    const user = userEvent.setup();
    const { state, sent } = changingServer({ maxDocuments: 50 });
    open("eddi-admin");
    const docs = await screen.findByTestId("team-library-maxDocuments");
    await user.clear(docs);
    await user.type(docs, "60");
    state.stored = { ...state.stored, maxDocuments: 75 };
    await user.click(screen.getByTestId("team-library-save"));
    expect(await screen.findByTestId("team-library-conflict")).toHaveTextContent("75");
    expect(sent).toHaveLength(0);
    expect(docs).toHaveValue(60);
    // Saving again is now a choice made knowing the other value.
    await user.click(screen.getByTestId("team-library-save"));
    await waitFor(() => expect(sent).toHaveLength(1));
    expect(sent[0]).toMatchObject({ maxDocuments: 60 });
    expect(screen.queryByTestId("team-library-conflict")).not.toBeInTheDocument();
  });

  it("writes nothing when the current settings cannot be read", async () => {
    workspaces(["engineering"]);
    const user = userEvent.setup();
    const { state, sent } = changingServer({ maxDocuments: 50 });
    open("eddi-admin");
    await user.type(await screen.findByTestId("team-library-retentionDays"), "90");
    state.fail = true;
    await user.click(screen.getByTestId("team-library-save"));
    expect(await screen.findByTestId("team-library-save-error")).toBeInTheDocument();
    expect(sent).toHaveLength(0);
  });

  it("holds the form while a save is pending", async () => {
    workspaces(["engineering"]);
    const user = userEvent.setup();
    changingServer({ maxDocuments: 50 });
    let release = () => {};
    const held = new Promise<void>((resolve) => (release = resolve));
    server.use(
      http.put("*/documentlibrary/teams/:spaceId+/settings", async () => {
        await held;
        return undefined;
      }),
    );
    open("eddi-admin");
    await user.type(await screen.findByTestId("team-library-retentionDays"), "90");
    await user.click(screen.getByTestId("team-library-save"));
    await waitFor(() => expect(screen.getByTestId("team-library-maxDocuments")).toBeDisabled());
    expect(screen.getByTestId("team-library-unit")).toBeDisabled();
    expect(screen.getByTestId("team-library-share")).toBeDisabled();
    release();
    await waitFor(() => expect(toast.success).toHaveBeenCalled());
  });

  it("refuses a value above the operator's maximum before sending it", async () => {
    workspaces(["engineering"]);
    const user = userEvent.setup();
    const sent = captureSettings();
    open("eddi-admin");
    const docs = await screen.findByTestId("team-library-maxDocuments");
    await user.type(docs, "201");
    expect(screen.getByRole("alert")).toHaveTextContent("The operator allows at most 200.");
    expect(docs).toHaveAttribute("aria-invalid", "true");
    expect(screen.getByTestId("team-library-save")).toBeDisabled();
    await user.clear(docs);
    await user.type(docs, "0");
    expect(screen.getByRole("alert")).toHaveTextContent("at least 1");
    await user.clear(docs);
    await user.type(docs, "200");
    await user.click(screen.getByTestId("team-library-save"));
    await waitFor(() => expect(sent).toHaveLength(1));
  });

  it("accepts any size where the operator sets no maximum, and blocks external sharing the operator forbids", async () => {
    workspaces(["engineering"]);
    const user = userEvent.setup();
    captureSettings({}, { maxDocuments: 0, allowExternalShare: false });
    open("eddi-admin");
    await user.type(await screen.findByTestId("team-library-maxDocuments"), "99999");
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
    expect(screen.getByTestId("team-library-share")).toBeDisabled();
    expect(screen.getByText("The operator does not allow this, so it has no effect.")).toBeInTheDocument();
  });

  it("shows the server's own message when it refuses a save", async () => {
    workspaces(["engineering"]);
    const user = userEvent.setup();
    captureSettings();
    server.use(
      http.put("*/documentlibrary/teams/:spaceId+/settings", () =>
        HttpResponse.json({ error: "maxDocuments must be at most 100.", code: "INVALID_SETTINGS" }, { status: 400 }),
      ),
    );
    open("eddi-admin");
    await user.type(await screen.findByTestId("team-library-maxDocuments"), "150");
    await user.click(screen.getByTestId("team-library-save"));
    expect(await screen.findByTestId("team-library-save-error")).toHaveTextContent("maxDocuments must be at most 100.");
    expect(screen.getByTestId("team-library-maxDocuments")).toHaveValue(150);
  });

  it("says that team libraries are off when the server answers 404", async () => {
    workspaces(["engineering"]);
    server.use(
      http.get("*/documentlibrary/teams/:spaceId+/settings", () =>
        HttpResponse.json({ error: "Not found.", code: "NOT_FOUND" }, { status: 404 }),
      ),
    );
    open("eddi-admin");
    const card = await screen.findByTestId("team-library-settings");
    expect(await within(card).findByTestId("team-library-disabled")).toHaveTextContent("eddi.documents.team-library.enabled=true");
  });
});
