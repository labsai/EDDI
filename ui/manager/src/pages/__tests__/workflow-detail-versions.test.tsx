import { describe, expect, it, vi, beforeEach } from "vitest";
import { act, render, screen, waitFor } from "@testing-library/react";
import { QueryClientProvider } from "@tanstack/react-query";
import { createMemoryRouter, Link, MemoryRouter, Outlet, Route, RouterProvider, Routes, useLocation } from "react-router-dom";
import { ThemeProvider } from "@eddi/ui";
import { createTestQueryClient, userEvent } from "@eddi/app-kit/test/test-utils";
import { NavigationGuardDialog } from "@eddi/app-kit/components/shared/navigation-guard-dialog";
import { WorkflowDetailPage } from "@/pages/workflow-detail";
import { server } from "@eddi/app-kit/test/mocks/server";
import { http, HttpResponse } from "msw";

const toastSuccess = vi.fn();
const toastError = vi.fn();
vi.mock("sonner", () => ({
  toast: Object.assign(vi.fn(), {
    success: (...args: unknown[]) => toastSuccess(...args),
    error: (...args: unknown[]) => toastError(...args),
    warning: vi.fn(),
  }),
}));

function Probe() {
  const location = useLocation();
  return <div data-testid="location">{location.pathname + location.search}</div>;
}

function renderWorkflow(search = "") {
  const queryClient = createTestQueryClient();
  return {
    ...render(
      <MemoryRouter initialEntries={[`/manage/workflowview/wf1${search}`]}>
        <QueryClientProvider client={queryClient}>
          <ThemeProvider defaultTheme="light" storageKey="eddi-theme-test">
            <Routes>
              <Route path="/manage/workflowview/:id" element={<WorkflowDetailPage />} />
              <Route path="*" element={null} />
            </Routes>
            {/* Outside the routes, so it survives a navigation away from the page. */}
            <Probe />
          </ThemeProvider>
        </QueryClientProvider>
      </MemoryRouter>,
    ),
    queryClient,
  };
}

/** An agent that references wf1 at the given version. */
function agentPinning(version: number) {
  return http.get("*/agentstore/agents/:id", () =>
    HttpResponse.json({
      workflows: [`eddi://ai.labs.workflow/workflowstore/workflows/wf1?version=${version}`],
      channels: [],
    }),
  );
}

async function removeFirstStep() {
  await waitFor(() => expect(screen.getByTestId("pipeline-step-count")).toHaveTextContent("6"));
  await userEvent.setup().click(screen.getAllByTestId(/^remove-ext-/)[0]!);
  await waitFor(() => expect(screen.getByTestId("dirty-indicator")).toBeInTheDocument());
}

describe("WorkflowDetailPage — versions and the agent", () => {
  beforeEach(() => {
    vi.clearAllMocks();
  });

  it("opens the workflow version the link names, not the newest", async () => {
    renderWorkflow("?version=1&agentId=agent1&agentVer=3");
    // wf1's descriptors only know version 2; the link says 1.
    await waitFor(() => expect(screen.getByTestId("version-badge")).toHaveTextContent("v1"));
  });

  // An agent link opens the version the agent pins, often an older one. The
  // store writes against the current version only, so Save, Save & Test,
  // delete and rename there were all a 409 after the edit had been made.
  it("shows an older version to read, and leads to the latest to edit", async () => {
    let writes = 0;
    server.use(
      agentPinning(1),
      // wf1 is at version 2 now.
      http.get("*/workflowstore/workflows/:id/currentversion", () => HttpResponse.json(2)),
      http.put("*/workflowstore/workflows/:id", () => {
        writes++;
        return new HttpResponse("Resource already modified. Local update is necessary.", { status: 409 });
      }),
    );
    renderWorkflow("?version=1&agentId=agent1&agentVer=3");
    const notice = await screen.findByTestId("workflow-old-version-notice");
    expect(notice).toHaveTextContent(/switch to the latest to edit/i);
    expect(notice).toHaveTextContent(/version 1\. The latest is version 2/);
    expect(screen.queryByTestId("save-btn")).not.toBeInTheDocument();
    expect(screen.queryByTestId("save-test-btn")).not.toBeInTheDocument();
    expect(screen.queryByTestId("delete-wf-btn")).not.toBeInTheDocument();
    for (const remove of screen.queryAllByTestId(/^remove-ext-/)) expect(remove).toBeDisabled();

    await userEvent.setup().click(screen.getByTestId("workflow-switch-to-latest"));
    await waitFor(() => expect(screen.queryByTestId("workflow-old-version-notice")).not.toBeInTheDocument());
    expect(await screen.findByTestId("save-btn")).toBeInTheDocument();
    // The breadcrumb and title name the version in the URL, so it follows.
    expect(screen.getByTestId("location")).toHaveTextContent("?version=2&agentId=agent1&agentVer=3");
    // From the latest, the agent's older pin is offered to be repointed.
    expect(await screen.findByTestId("agent-pin-update")).toBeInTheDocument();
    expect(writes).toBe(0);
  });

  // The version list refetches. A newer version saved meanwhile must not turn
  // the page read-only under unsaved edits, and Switch to latest must not drop
  // them (and the configs created for them) without asking.
  it("keeps Save and Discard when a newer version appears under unsaved edits, and does not switch away from them", async () => {
    let current = 2;
    server.use(http.get("*/workflowstore/workflows/:id/currentversion", () => HttpResponse.json(current)));
    const { queryClient } = renderWorkflow();
    await removeFirstStep();
    expect(screen.queryByTestId("workflow-old-version-notice")).not.toBeInTheDocument();

    current = 3;
    await queryClient.invalidateQueries();
    const notice = await screen.findByTestId("workflow-old-version-notice");
    await waitFor(() => expect(notice).toHaveTextContent(/discard them/i));
    expect(screen.getByTestId("save-btn")).toBeInTheDocument();
    expect(screen.getByTestId("dirty-indicator")).toBeInTheDocument();
    expect(screen.getByTestId("workflow-switch-to-latest")).toBeDisabled();
  });

  it("warns that the agent pins another version, and says what each fix does", async () => {
    server.use(agentPinning(1));
    renderWorkflow("?version=2&agentId=agent1&agentVer=3");
    const banner = await screen.findByTestId("agent-pin-mismatch");
    expect(banner).toHaveTextContent("version 1");
    expect(screen.getByTestId("agent-pin-switch")).toBeInTheDocument();
    expect(screen.getByTestId("agent-pin-update")).toBeInTheDocument();
  });

  it("shows no warning when the agent uses the version on screen", async () => {
    renderWorkflow("?version=2&agentId=agent1&agentVer=3");
    await waitFor(() => expect(screen.getByTestId("pipeline-step-count")).toHaveTextContent("6"));
    await screen.findByTestId("save-test-btn");
    expect(screen.queryByTestId("agent-pin-mismatch")).not.toBeInTheDocument();
  });

  it("refuses to save, before writing anything, when the agent would not change", async () => {
    const writes: string[] = [];
    server.use(
      agentPinning(1),
      http.put("*/workflowstore/workflows/:id", () => {
        writes.push("workflow");
        return new HttpResponse(null, { status: 200 });
      }),
      http.put("*/agentstore/agents/:id", () => {
        writes.push("agent");
        return new HttpResponse(null, { status: 200 });
      }),
    );
    renderWorkflow("?version=2&agentId=agent1&agentVer=3");
    await removeFirstStep();
    await userEvent.setup().click(screen.getByTestId("save-btn"));

    await waitFor(() => expect(toastError).toHaveBeenCalled());
    expect(String(toastError.mock.calls[0]![0])).toContain("Nothing was saved");
    expect(writes).toEqual([]);
  });

  it("Save & Test refuses the same way instead of deploying an unchanged agent", async () => {
    const writes: string[] = [];
    server.use(
      agentPinning(1),
      http.put("*/workflowstore/workflows/:id", () => {
        writes.push("workflow");
        return new HttpResponse(null, { status: 200 });
      }),
      http.put("*/agentstore/agents/:id", () => {
        writes.push("agent");
        return new HttpResponse(null, { status: 200 });
      }),
      http.post("*/administration/*/deploy/*/*", () => {
        writes.push("deploy");
        return new HttpResponse(null, { status: 202 });
      }),
    );
    renderWorkflow("?version=2&agentId=agent1&agentVer=3");
    await removeFirstStep();
    await userEvent.setup().click(screen.getByTestId("save-test-btn"));

    await waitFor(() => expect(toastError).toHaveBeenCalled());
    expect(writes).toEqual([]);
  });

  it("cascades a plain Save into the agent, and says the result is not live", async () => {
    let agentBody: { workflows?: string[] } | undefined;
    server.use(
      http.put("*/agentstore/agents/:id", async ({ request, params }) => {
        agentBody = (await request.json()) as { workflows?: string[] };
        return new HttpResponse(null, {
          status: 200,
          headers: { Location: `eddi://ai.labs.agent/agentstore/agents/${params.id}?version=4` },
        });
      }),
    );
    renderWorkflow("?version=2&agentId=agent1&agentVer=3");
    await removeFirstStep();
    await userEvent.setup().click(screen.getByTestId("save-btn"));

    await waitFor(() => expect(agentBody).toBeDefined());
    expect(agentBody!.workflows).toEqual([
      "eddi://ai.labs.workflow/workflowstore/workflows/wf1?version=3",
    ]);
    await waitFor(() => expect(toastSuccess).toHaveBeenCalled());
    expect(String(toastSuccess.mock.calls[0]![0])).toContain("v4");
    // A reload opens what was saved: the new workflow in the new agent version.
    await waitFor(() => expect(screen.getByTestId("location")).toHaveTextContent("?version=3&agentId=agent1&agentVer=4"));
  });

  it("follows the saved workflow in the address when only the agent update failed", async () => {
    server.use(http.put("*/agentstore/agents/:id", () => new HttpResponse(null, { status: 500 })));
    renderWorkflow("?version=2&agentId=agent1&agentVer=3");
    await removeFirstStep();
    await userEvent.setup().click(screen.getByTestId("save-btn"));
    await waitFor(() => expect(toastError).toHaveBeenCalled());
    await waitFor(() => expect(screen.getByTestId("location")).toHaveTextContent("?version=3&agentId=agent1&agentVer=3"));
  });

  // 2 is the version the save started from: choosing it again is a choice too.
  it.each([1, 2])("stays on version %i chosen while the agent was still being written", async (chosen) => {
    let finish = () => {};
    const held = new Promise<void>((resolve) => (finish = resolve));
    let agentWrites = 0;
    server.use(
      http.put("*/agentstore/agents/:id", async ({ params }) => {
        agentWrites++;
        await held;
        return new HttpResponse(null, {
          status: 200,
          headers: { Location: `eddi://ai.labs.agent/agentstore/agents/${params.id}?version=4` },
        });
      }),
    );
    const router = createMemoryRouter([{ path: "/manage/workflowview/:id", element: <><WorkflowDetailPage /><Probe /></> }], {
      initialEntries: ["/manage/workflowview/wf1?version=2&agentId=agent1&agentVer=3"],
    });
    render(
      <QueryClientProvider client={createTestQueryClient()}>
        <ThemeProvider defaultTheme="light" storageKey="eddi-theme-test">
          <RouterProvider router={router} />
        </ThemeProvider>
      </QueryClientProvider>,
    );
    await removeFirstStep();
    await userEvent.setup().click(screen.getByTestId("save-btn"));
    await waitFor(() => expect(agentWrites).toBe(1));
    // The saved workflow is in the address before the agent is written.
    await waitFor(() => expect(screen.getByTestId("location")).toHaveTextContent("?version=3&agentId=agent1&agentVer=3"));
    await act(() => router.navigate(`/manage/workflowview/wf1?version=${chosen}&agentId=agent1&agentVer=3`));
    finish();
    // The agent version follows; the workflow version the user opened stays.
    await waitFor(() => expect(screen.getByTestId("location")).toHaveTextContent(`?version=${chosen}&agentId=agent1&agentVer=4`));
    expect(screen.getByTestId("version-badge")).toHaveTextContent(`v${chosen}`);
  });

  it("a plain Save without an agent context writes only the workflow", async () => {
    let agentWrites = 0;
    server.use(
      http.put("*/agentstore/agents/:id", () => {
        agentWrites++;
        return new HttpResponse(null, { status: 200 });
      }),
    );
    renderWorkflow();
    await removeFirstStep();
    await userEvent.setup().click(screen.getByTestId("save-btn"));
    await waitFor(() => expect(screen.getByTestId("save-feedback")).toHaveTextContent(/saved/i));
    expect(agentWrites).toBe(0);
    // The link named no version, so it keeps meaning the latest.
    expect(screen.getByTestId("location")).toHaveTextContent(/^\/manage\/workflowview\/wf1$/);
  });

  it("names the real reason a save failed instead of a generic message", async () => {
    server.use(
      http.put("*/workflowstore/workflows/:id", () =>
        HttpResponse.json({ error: "Version conflict: workflow was changed" }, { status: 409 }),
      ),
    );
    renderWorkflow();
    await removeFirstStep();
    await userEvent.setup().click(screen.getByTestId("save-btn"));
    await waitFor(() => expect(screen.getByTestId("save-feedback")).toBeInTheDocument());
    expect(screen.getByTestId("save-feedback")).not.toHaveTextContent("Failed to save workflow");
  });
});

describe("WorkflowDetailPage — leaving with unsaved edits", () => {
  // Changing the address during the save would make the router drop the
  // navigation it holds, and "Save & leave" would save but stay.
  it("Save & leave saves and then leaves", async () => {
    let finish = () => {};
    const held = new Promise<void>((resolve) => (finish = resolve));
    const saved: { kind: string; body: { workflowSteps?: unknown[]; workflows?: string[] } }[] = [];
    server.use(
      http.put("*/workflowstore/workflows/:id", async ({ request, params }) => {
        saved.push({ kind: "workflow", body: (await request.json()) as object });
        return new HttpResponse(null, {
          status: 200,
          headers: { Location: `eddi://ai.labs.workflow/workflowstore/workflows/${params.id}?version=3` },
        });
      }),
      http.put("*/agentstore/agents/:id", async ({ request, params }) => {
        saved.push({ kind: "agent", body: (await request.json()) as object });
        await held;
        return new HttpResponse(null, {
          status: 200,
          headers: { Location: `eddi://ai.labs.agent/agentstore/agents/${params.id}?version=4` },
        });
      }),
    );
    const router = createMemoryRouter(
      [
        {
          element: (
            <>
              <NavigationGuardDialog />
              <Link to="/elsewhere" data-testid="leave-link">leave</Link>
              <Probe />
              <Outlet />
            </>
          ),
          children: [
            { path: "/manage/workflowview/:id", element: <WorkflowDetailPage /> },
            { path: "/elsewhere", element: null },
          ],
        },
      ],
      { initialEntries: ["/manage/workflowview/wf1?version=2&agentId=agent1&agentVer=3"] },
    );
    render(
      <QueryClientProvider client={createTestQueryClient()}>
        <ThemeProvider defaultTheme="light" storageKey="eddi-theme-test">
          <RouterProvider router={router} />
        </ThemeProvider>
      </QueryClientProvider>,
    );
    await removeFirstStep();
    const user = userEvent.setup();
    await user.click(screen.getByTestId("leave-link"));
    await user.click(await screen.findByTestId("unsaved-save"));
    // Still here until the last write has landed.
    await waitFor(() => expect(saved.map((s) => s.kind)).toEqual(["workflow", "agent"]));
    expect(screen.getByTestId("location")).toHaveTextContent("/manage/workflowview/wf1");
    finish();
    await waitFor(() => expect(screen.getByTestId("location")).toHaveTextContent(/^\/elsewhere$/));
    // Leaving without the edit would end on the same page.
    expect(saved[0]!.body.workflowSteps).toHaveLength(5);
    expect(saved[1]!.body.workflows).toEqual(["eddi://ai.labs.workflow/workflowstore/workflows/wf1?version=3"]);
  });
});

describe("WorkflowDetailPage — a step added in this session", () => {
  async function addExistingLlm() {
    const user = userEvent.setup();
    await waitFor(() => expect(screen.getByTestId("pipeline-step-count")).toHaveTextContent("6"));
    await user.click(screen.getByTestId("add-extension-btn"));
    await user.click(await screen.findByTestId("ext-option-eddi://ai.labs.llm"));
    const existing = await screen.findAllByTestId(/^existing-resource-/);
    await user.click(existing[0]!);
    await waitFor(() => expect(screen.getByTestId("pipeline-step-count")).toHaveTextContent("7"));
    return user;
  }

  it("cannot be edited until the workflow is saved, and saving first lets it be", async () => {
    renderWorkflow("?version=2&agentId=agent1&agentVer=3");
    const user = await addExistingLlm();

    // It exists only in unsaved state, so the resource editor could not cascade
    // into it: there is no link, only a way to save first.
    const unsaved = screen.getAllByTestId(/^unsaved-step-/);
    expect(unsaved).toHaveLength(1);
    const index = unsaved[0]!.getAttribute("data-testid")!.replace("unsaved-step-", "");
    expect(screen.getByTestId(`pipeline-item-${index}`).querySelector("a[href]")).toBeNull();

    await user.click(screen.getByTestId(`save-and-edit-${index}`));

    // The workflow was saved, then the resource opened against the NEW workflow version.
    await waitFor(() => expect(screen.getByTestId("location")).toHaveTextContent("/manage/resources/llm/"));
    const url = new URL(screen.getByTestId("location").textContent!, "http://x");
    expect(url.searchParams.get("wfId")).toBe("wf1");
    expect(url.searchParams.get("wfVer")).toBe("3");
    expect(url.searchParams.get("agentVer")).toBe("4");
  });

  it("shows no delete-created option when the discarded edit created nothing", async () => {
    renderWorkflow();
    await waitFor(() => expect(screen.getByTestId("pipeline-step-count")).toHaveTextContent("6"));
    // A removed step is dirty enough to discard; the created-resource checkbox
    // only shows when something was created, which "Create new" records.
    await userEvent.setup().click(screen.getAllByTestId(/^remove-ext-/)[0]!);
    await userEvent.setup().click(screen.getByTestId("discard-btn"));
    await screen.findByTestId("unsaved-confirm");
    expect(screen.queryByTestId("discard-delete-created")).not.toBeInTheDocument();
  });
});

describe("WorkflowDetailPage — discarding", () => {
  it("asks before discarding, and keeps the edits on Cancel", async () => {
    renderWorkflow();
    await removeFirstStep();
    const user = userEvent.setup();
    await user.click(screen.getByTestId("discard-btn"));
    await user.click(await screen.findByTestId("unsaved-cancel"));
    expect(screen.getByTestId("dirty-indicator")).toBeInTheDocument();
    expect(screen.getByTestId("pipeline-step-count")).toHaveTextContent("5");

    await user.click(screen.getByTestId("discard-btn"));
    await user.click(await screen.findByTestId("unsaved-confirm"));
    await waitFor(() => expect(screen.queryByTestId("dirty-indicator")).not.toBeInTheDocument());
    expect(screen.getByTestId("pipeline-step-count")).toHaveTextContent("6");
  });

  it("saves with Ctrl+S", async () => {
    let puts = 0;
    server.use(
      http.put("*/workflowstore/workflows/:id", () => {
        puts++;
        return new HttpResponse(null, {
          status: 200,
          headers: { Location: "eddi://ai.labs.workflow/workflowstore/workflows/wf1?version=3" },
        });
      }),
    );
    renderWorkflow();
    await removeFirstStep();
    const user = userEvent.setup();
    await user.keyboard("{Control>}s{/Control}");
    await waitFor(() => expect(puts).toBe(1));
  });
});

describe("WorkflowDetailPage — viewers", () => {
  it("shows the pipeline without any editing controls to a viewer", async () => {
    server.use(
      http.get("*/descriptorstore/descriptors/:id", ({ request }) => {
        const version = Number(new URL(request.url).searchParams.get("version") ?? 1);
        return HttpResponse.json({
          resource: `eddi://ai.labs.workflow/workflowstore/workflows/wf1?version=${version}`,
          name: "Shared workflow",
          description: "",
          createdOn: 1,
          lastModifiedOn: 2,
          callerLevel: "VIEW",
        });
      }),
    );
    renderWorkflow("?agentId=agent1&agentVer=3");
    await waitFor(() => expect(screen.getByText("Shared workflow")).toBeInTheDocument());
    await waitFor(() => expect(screen.getByTestId("pipeline-step-count")).toHaveTextContent("6"));
    expect(screen.queryByTestId("save-btn")).not.toBeInTheDocument();
    expect(screen.queryByTestId("discard-btn")).not.toBeInTheDocument();
    expect(screen.queryByTestId("save-test-btn")).not.toBeInTheDocument();
    expect(screen.queryByTestId("add-extension-btn")).not.toBeInTheDocument();
    expect(screen.queryByTestId("workflow-title-edit")).not.toBeInTheDocument();
  });
});

describe("WorkflowDetailPage — renaming", () => {
  it("renames the workflow in place", async () => {
    const patches: unknown[] = [];
    server.use(
      http.patch("*/descriptorstore/descriptors/:id", async ({ request }) => {
        patches.push(await request.json());
        return new HttpResponse(null, { status: 200 });
      }),
    );
    renderWorkflow();
    const user = userEvent.setup();
    await user.click(await screen.findByTestId("workflow-title-edit"));
    const name = screen.getByTestId("workflow-title-name");
    await user.clear(name);
    await user.type(name, "Renamed pipeline");
    await user.click(screen.getByTestId("workflow-title-save"));
    await waitFor(() => expect(patches).toHaveLength(1));
    expect(patches[0]).toMatchObject({ document: { name: "Renamed pipeline" } });
  });
});
