import { afterEach, describe, expect, it } from "vitest";
import { fireEvent, screen, waitFor, within } from "@testing-library/react";
import { render } from "@testing-library/react";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { createMemoryRouter, RouterProvider } from "react-router-dom";
import { http, HttpResponse } from "msw";
import { ThemeProvider } from "@eddi/ui";
import { NavigationGuardDialog } from "@eddi/app-kit/components/shared/navigation-guard-dialog";
import { userEvent } from "@eddi/app-kit/test/test-utils";
import { server } from "@eddi/app-kit/test/mocks/server";
import { AgentDetailPage } from "@/pages/agent-detail";
import { openTab } from "./open-tab";

/** A data router, so the app's unsaved-changes blocker is in play. */
function renderAt(url: string) {
  const router = createMemoryRouter(
    [
      {
        path: "/manage/agentview/:id",
        element: (
          <>
            <AgentDetailPage />
            <NavigationGuardDialog />
          </>
        ),
      },
    ],
    { initialEntries: [url] },
  );
  const client = new QueryClient({ defaultOptions: { queries: { retry: false }, mutations: { retry: false } } });
  render(
    <QueryClientProvider client={client}>
      <ThemeProvider defaultTheme="light" storageKey="eddi-theme-test-tabs">
        <RouterProvider router={router} />
      </ThemeProvider>
    </QueryClientProvider>,
  );
  return router;
}

const selectedTab = () => screen.getByRole("tab", { selected: true }).getAttribute("data-testid");
const ready = () => screen.findByTestId("agent-tab-overview");

afterEach(() => {
  server.resetHandlers();
  window.localStorage.clear();
});

describe("agent page tabs — URL", () => {
  it("opens Overview by default and for an unknown value, and the tab named by ?tab=", async () => {
    renderAt("/manage/agentview/agent1?tab=nonsense");
    await ready();
    expect(selectedTab()).toBe("agent-tab-overview");
  });

  it("opens the tab named in the URL", async () => {
    renderAt("/manage/agentview/agent1?tab=memory");
    await ready();
    expect(selectedTab()).toBe("agent-tab-memory");
  });

  it("writes the tab into the URL, keeping other parameters and replacing history", async () => {
    const router = renderAt("/manage/agentview/agent1?keep=1");
    await ready();
    await openTab("safety");
    expect(router.state.location.search).toBe("?keep=1&tab=safety");
    expect(router.state.historyAction).toBe("REPLACE");
    await openTab("overview");
    expect(router.state.location.search).toBe("?keep=1");
  });

  it("opens Quality and the Health panel for #health, and a tab click leaves the hash behind", async () => {
    const router = renderAt("/manage/agentview/agent1#health");
    await ready();
    expect(selectedTab()).toBe("agent-tab-quality");
    expect(await screen.findByTestId("agent-health-toggle")).toHaveAttribute("aria-expanded", "true");
    await openTab("memory");
    expect(router.state.location.hash).toBe("");
    expect(selectedTab()).toBe("agent-tab-memory");
  });

  it("opens the section's tab for #oversight and keeps it open after leaving the hash", async () => {
    renderAt("/manage/agentview/agent1#oversight");
    await ready();
    expect(selectedTab()).toBe("agent-tab-safety");
    expect(screen.getByTestId("hitl-oversight-toggle")).toHaveAttribute("aria-expanded", "true");
    await openTab("memory");
    await openTab("safety");
    expect(screen.getByTestId("hitl-oversight-toggle")).toHaveAttribute("aria-expanded", "true");
  });

  it("opens Quality for #outcomes", async () => {
    renderAt("/manage/agentview/agent1#outcomes");
    await ready();
    expect(selectedTab()).toBe("agent-tab-quality");
  });

  it("does not load Health, golden conversations or change history before their tab is shown", async () => {
    const requested: string[] = [];
    server.events.on("request:start", ({ request }) => requested.push(new URL(request.url).pathname));
    renderAt("/manage/agentview/agent1");
    await screen.findByTestId("env-badges");
    expect(screen.queryByTestId("agent-health-panel")).not.toBeInTheDocument();
    expect(screen.queryByTestId("agent-tests-section")).not.toBeInTheDocument();
    expect(screen.queryByTestId("change-history")).not.toBeInTheDocument();
    expect(requested.filter((p) => p.includes("health"))).toEqual([]);
    await openTab("quality");
    expect(screen.getByTestId("agent-tests-section")).toBeInTheDocument();
    server.events.removeAllListeners("request:start");
  });

  it("starts another agent on the tab its own URL names", async () => {
    const router = renderAt("/manage/agentview/agent1?tab=memory");
    await ready();
    await router.navigate("/manage/agentview/agent2");
    await waitFor(() => expect(selectedTab()).toBe("agent-tab-overview"));
  });
});

describe("agent page tabs — keyboard", () => {
  it("moves with the arrow keys, Home and End, with one tab in the tab order", async () => {
    renderAt("/manage/agentview/agent1");
    await ready();
    screen.getByTestId("agent-tab-overview").focus();
    await userEvent.keyboard("{ArrowRight}");
    expect(selectedTab()).toBe("agent-tab-behavior");
    expect(screen.getByTestId("agent-tab-behavior")).toHaveFocus();
    await userEvent.keyboard("{End}");
    expect(selectedTab()).toBe("agent-tab-advanced");
    await userEvent.keyboard("{ArrowRight}");
    expect(selectedTab()).toBe("agent-tab-overview");
    await userEvent.keyboard("{ArrowLeft}");
    expect(selectedTab()).toBe("agent-tab-advanced");
    await userEvent.keyboard("{Home}");
    expect(selectedTab()).toBe("agent-tab-overview");
    expect(screen.getAllByRole("tab").filter((t) => t.tabIndex === 0)).toHaveLength(1);
    expect(screen.getByRole("tabpanel")).toHaveAttribute("aria-labelledby", "agent-tab-overview");
  });
});

describe("agent page tabs — edits across tabs", () => {
  it("keeps edits and invalid input, marks the tabs, and never asks to leave", async () => {
    renderAt("/manage/agentview/agent1");
    await ready();
    await openTab("behavior");
    await userEvent.click(screen.getByRole("button", { name: /^Limits/ }));
    fireEvent.change(screen.getByTestId("max-cost-per-conversation"), { target: { value: "-1" } });
    expect(screen.getByTestId("agent-tab-behavior-invalid")).toBeInTheDocument();
    await openTab("memory");
    expect(screen.queryByTestId("unsaved-confirm")).not.toBeInTheDocument();
    await userEvent.click(screen.getByTestId("auto-snapshot-enabled"));
    expect(screen.getByTestId("agent-tab-memory-modified")).toBeInTheDocument();
    await openTab("overview");
    expect(screen.queryByTestId("unsaved-confirm")).not.toBeInTheDocument();
    await openTab("behavior");
    expect(screen.getByTestId("max-cost-per-conversation")).toHaveValue(-1);
  });

  it("opens the tab with the invalid value when saving, and writes nothing", async () => {
    let writes = 0;
    server.use(
      http.put("*/agentstore/agents/:id", () => {
        writes++;
        return new HttpResponse(null, { status: 200 });
      }),
    );
    renderAt("/manage/agentview/agent1");
    await ready();
    await openTab("behavior");
    await userEvent.click(screen.getByRole("button", { name: /^Limits/ }));
    fireEvent.change(screen.getByTestId("max-cost-per-conversation"), { target: { value: "-1" } });
    await openTab("memory");
    await userEvent.click(screen.getByTestId("auto-snapshot-enabled"));
    await userEvent.click(screen.getByTestId("save-btn"));
    expect(selectedTab()).toBe("agent-tab-behavior");
    expect(writes).toBe(0);
  });

  it("asks nothing for a tab change with unsaved edits, but still guards leaving the page", async () => {
    const router = renderAt("/manage/agentview/agent1?tab=memory");
    await ready();
    await userEvent.click(await screen.findByTestId("auto-snapshot-enabled"));
    await openTab("advanced");
    expect(screen.queryByTestId("unsaved-confirm")).not.toBeInTheDocument();
    void router.navigate("/manage/agentview/agent2");
    expect(await screen.findByTestId("unsaved-confirm")).toBeInTheDocument();
  });

  it("leaves the tab buttons usable for a read-only viewer", async () => {
    server.use(
      http.get("*/descriptorstore/descriptors/:id", ({ params }) => {
        if (params.id !== "agent1") return undefined;
        return HttpResponse.json({
          resource: "eddi://ai.labs.agent/agentstore/agents/agent1?version=1",
          name: "Support Agent",
          callerLevel: "VIEW",
        });
      }),
    );
    renderAt("/manage/agentview/agent1");
    await ready();
    // Read-only for real, or the checks below would hold for an editor too.
    await openTab("memory");
    expect(await screen.findByTestId("auto-snapshot-enabled")).toBeDisabled();
    for (const tab of screen.getAllByRole("tab")) expect(tab).toBeEnabled();
    await openTab("safety");
    expect(within(screen.getByRole("tabpanel")).getByTestId("approvals-link")).toHaveAttribute("href", "/manage/approvals");
  });
});
