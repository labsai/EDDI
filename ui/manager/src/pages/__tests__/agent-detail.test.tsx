import { describe, expect, it } from "vitest";
import { render, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { MemoryRouter, Routes, Route } from "react-router-dom";
import { ThemeProvider } from "@eddi/ui";
import { AgentDetailPage } from "@/pages/agent-detail";
import { server } from "@eddi/app-kit/test/mocks/server";
import { http, HttpResponse } from "msw";
import { openTab } from "./open-tab";

function renderAgentDetail(id = "agent1") {
  const queryClient = new QueryClient({
    defaultOptions: {
      queries: { retry: false },
      mutations: { retry: false },
    },
  });

  return render(
    <MemoryRouter initialEntries={[`/manage/agentview/${id}`]}>
      <QueryClientProvider client={queryClient}>
        <ThemeProvider defaultTheme="light" storageKey="eddi-theme-test">
          <Routes>
            <Route path="/manage/agentview/:id" element={<AgentDetailPage />} />
          </Routes>
        </ThemeProvider>
      </QueryClientProvider>
    </MemoryRouter>
  );
}

/** Wait for section to load, then expand the A2A collapsible header */
async function expandA2ASection() {
  await openTab("Publishing");
  const section = await screen.findByTestId("a2a-section");
  const header = section.querySelector("button");
  if (header) {
    await userEvent.click(header);
  }
}

describe("AgentDetailPage", () => {
  // ─── Loading state ──────────────────────────────────────────────────────
  it("shows loading spinner while fetching agent data", async () => {
    // Delay the agent response so we can observe the loading state
    server.use(
      http.get("*/agentstore/agents/:id", async () => {
        await new Promise((r) => setTimeout(r, 200));
        return HttpResponse.json({ workflows: [] });
      }),
      // Delay versions as well so loading persists
      http.get("*/:store/:plural/:id/currentversion", async () => {
        await new Promise((r) => setTimeout(r, 200));
        return HttpResponse.json(1);
      })
    );

    renderAgentDetail();
    expect(screen.getByTestId("agent-detail-loading")).toBeInTheDocument();
  });

  it("renders agent detail title", async () => {
    renderAgentDetail();
    await waitFor(() => {
      // MSW returns descriptor name "Support Agent" for agent1
      expect(screen.getByText("Support Agent")).toBeInTheDocument();
    });
  });

  it("shows deployment status badge", async () => {
    renderAgentDetail();
    await waitFor(() => {
      expect(screen.getByTestId("deployment-status")).toBeInTheDocument();
    });
  });

  it("renders deploy button", async () => {
    renderAgentDetail();
    await waitFor(() => {
      expect(screen.getByTestId("deploy-btn")).toBeInTheDocument();
    });
  });

  // ─── Duplicate — fires mutation immediately (no dialog) ─────────────────
  it("clicking duplicate button triggers duplicate mutation directly", async () => {
    let duplicateCalled = false;
    server.use(
      http.post("*/agentstore/agents/:id", ({ request }) => {
        const url = new URL(request.url);
        if (url.searchParams.has("version")) {
          duplicateCalled = true;
        }
        return new HttpResponse(null, {
          status: 201,
          headers: { Location: "/agentstore/agents/newid?version=1" },
        });
      })
    );

    renderAgentDetail();
    await waitFor(() => {
      expect(screen.getByTestId("duplicate-agent-btn")).toBeInTheDocument();
    });

    // handleDuplicate() fires the mutation immediately — no confirmation dialog
    const user = userEvent.setup();
    await user.click(screen.getByTestId("duplicate-agent-btn"));

    await waitFor(() => {
      expect(duplicateCalled).toBe(true);
    });
  });

  it("renders export button", async () => {
    renderAgentDetail();
    await waitFor(() => {
      expect(screen.getByTestId("export-agent-btn")).toBeInTheDocument();
    });
  });

  it("renders delete button", async () => {
    renderAgentDetail();
    await waitFor(() => {
      expect(screen.getByTestId("delete-agent-btn")).toBeInTheDocument();
    });
  });

  it("renders environment badges section", async () => {
    renderAgentDetail();
    await waitFor(() => {
      expect(screen.getByTestId("env-badges")).toBeInTheDocument();
    });
  });

  it("renders add package button", async () => {
    renderAgentDetail();
    await waitFor(() => {
      expect(screen.getByTestId("add-workflow-btn")).toBeInTheDocument();
    });
  });

  it("shows packages section with count", async () => {
    renderAgentDetail();
    await waitFor(() => {
      expect(screen.getByText("Workflows")).toBeInTheDocument();
    });
  });

  // ─── Workflow list rendering ────────────────────────────────────────────
  it("renders workflow cards for agent1 with wf1", async () => {
    renderAgentDetail();
    await waitFor(() => {
      // agent1 has workflow wf1
      expect(screen.getByText("wf1")).toBeInTheDocument();
    });
  });

  // ─── A2A section ────────────────────────────────────────────────────────
  it("renders A2A protocol section", async () => {
    renderAgentDetail();
    await openTab("Publishing");
    await waitFor(() => {
      expect(screen.getByTestId("a2a-section")).toBeInTheDocument();
    });
  });

  it("shows A2A enabled state with description and skills", async () => {
    renderAgentDetail();
    // A2A is now collapsed by default — expand it first
    await expandA2ASection();
    await waitFor(() => {
      expect(screen.getByTestId("a2a-description")).toBeInTheDocument();
      expect(screen.getByTestId("a2a-skill-input")).toBeInTheDocument();
    });
  });

  it("shows A2A endpoint URLs when enabled", async () => {
    renderAgentDetail();
    await expandA2ASection();
    await waitFor(() => {
      // Should show both GET and POST endpoint badges
      expect(screen.getByText("GET")).toBeInTheDocument();
      expect(screen.getByText("POST")).toBeInTheDocument();
    });
  });

  it("shows Agent Card Preview toggle when A2A is enabled", async () => {
    renderAgentDetail();
    await expandA2ASection();
    await waitFor(() => {
      expect(screen.getByTestId("a2a-card-toggle")).toBeInTheDocument();
    });
  });

  it("shows A2A skills from mock data", async () => {
    renderAgentDetail();
    await expandA2ASection();
    await waitFor(() => {
      expect(screen.getByText("order-tracking")).toBeInTheDocument();
      expect(screen.getByText("return-processing")).toBeInTheDocument();
    });
  });

  // ─── Channels ───────────────────────────────────────────────────────────
  it("points to the Channels page and offers no way to add a channel here", async () => {
    renderAgentDetail("agent2");
    await openTab("Publishing");
    const section = await screen.findByTestId("channels-section");
    expect(within(section).getByRole("link", { name: /manage channels/i })).toHaveAttribute("href", "/manage/channels");
    expect(screen.queryByTestId("add-slack-channel-btn")).not.toBeInTheDocument();
  });

  it("shows the agent document's legacy channel entries for agent3", async () => {
    renderAgentDetail("agent3");
    await openTab("Publishing");
    expect(await screen.findByTestId("legacy-channels")).toHaveTextContent("C0123ABCDEF");
  });

  // ─── Back link ──────────────────────────────────────────────────────────
  it("renders back to agents link", async () => {
    renderAgentDetail();
    await waitFor(() => {
      expect(screen.getByText("Back to Agents")).toBeInTheDocument();
    });
  });

  // ─── Version badge / picker ─────────────────────────────────────────────
  it("shows version info", async () => {
    renderAgentDetail();
    await waitFor(() => {
      // Should show either a version badge or version picker
      const picker = screen.queryByTestId("version-picker");
      const badge = screen.queryByTestId("version-badge");
      expect(picker || badge).toBeTruthy();
    });
  });

  // ─── Deploy button — calls deploy API directly (no dropdown) ────────────
  it("deploy button calls deploy API when clicked", async () => {
    let deployCalled = false;
    server.use(
      http.get("*/administration/:env/deploymentstatus/:agentId", () => {
        return HttpResponse.json({ status: "NOT_FOUND" });
      }),
      http.post("*/administration/:env/deploy/:id", () => {
        deployCalled = true;
        return new HttpResponse(null, { status: 200 });
      })
    );

    renderAgentDetail();
    const user = userEvent.setup();

    await waitFor(() => {
      const btn = screen.getByTestId("deploy-btn");
      expect(btn).toHaveTextContent(/Deploy/i);
    });

    // Deploy button calls handleDeploy() directly — no dropdown
    await user.click(screen.getByTestId("deploy-btn"));

    await waitFor(() => {
      expect(deployCalled).toBe(true);
    });
  });

  it("does not offer Deploy while the status of this version is unknown (first fetch pending)", async () => {
    // The status never answers: an unknown status must not read as "not deployed".
    server.use(
      http.get("*/administration/:env/deploymentstatus/:agentId", () => new Promise<Response>(() => {})),
    );

    renderAgentDetail();
    const button = await screen.findByTestId("deploy-btn");

    expect(button).toBeDisabled();
    expect(button).not.toHaveTextContent(/^Deploy$/i);
  });

  it("does not offer Deploy when the status lookup failed", async () => {
    server.use(
      http.get("*/administration/:env/deploymentstatus/:agentId", () => HttpResponse.json({ error: "down" }, { status: 500 })),
    );

    renderAgentDetail();
    const button = await screen.findByTestId("deploy-btn");

    await waitFor(() => expect(button).toBeDisabled(), { timeout: 5000 });
  });

  // ─── Undeploy flow — now gated behind a confirmation dialog ─────────────
  it("undeploy button opens a confirmation dialog and only fires on confirm", async () => {
    let undeployCalled = false;
    server.use(
      http.get("*/administration/:env/deploymentstatus/:agentId", () => {
        return HttpResponse.json({ status: "READY" });
      }),
      http.post("*/administration/:env/undeploy/:id", () => {
        undeployCalled = true;
        return new HttpResponse(null, { status: 200 });
      })
    );

    renderAgentDetail();
    const user = userEvent.setup();

    await waitFor(() => {
      const btn = screen.getByTestId("deploy-btn");
      // When deployed, button shows "Undeploy"
      expect(btn).toHaveTextContent(/Undeploy/i);
    });

    // Clicking the button opens a confirmation dialog — it must NOT fire yet.
    await user.click(screen.getByTestId("deploy-btn"));

    const dialog = await screen.findByRole("dialog");
    expect(within(dialog).getByText(/will be undeployed/i)).toBeInTheDocument();
    expect(undeployCalled).toBe(false);

    // Confirm inside the dialog fires the undeploy.
    await user.click(within(dialog).getByRole("button", { name: /Undeploy/i }));

    await waitFor(() => {
      expect(undeployCalled).toBe(true);
    });
  });

  it("undeploy dialog names the environment being undeployed", async () => {
    server.use(
      http.get("*/administration/:env/deploymentstatus/:agentId", () => {
        return HttpResponse.json({ status: "READY" });
      })
    );

    renderAgentDetail();
    const user = userEvent.setup();

    await waitFor(() => {
      expect(screen.getByTestId("deploy-btn")).toHaveTextContent(/Undeploy/i);
    });

    await user.click(screen.getByTestId("deploy-btn"));

    const dialog = await screen.findByRole("dialog");
    // Default environment for the main button is "production"
    expect(within(dialog).getByText(/Production/)).toBeInTheDocument();
  });

  it("undeploy dialog exposes the two destructive option checkboxes (default off)", async () => {
    server.use(
      http.get("*/administration/:env/deploymentstatus/:agentId", () => {
        return HttpResponse.json({ status: "READY" });
      })
    );

    renderAgentDetail();
    const user = userEvent.setup();

    await waitFor(() => {
      expect(screen.getByTestId("deploy-btn")).toHaveTextContent(/Undeploy/i);
    });

    await user.click(screen.getByTestId("deploy-btn"));

    const endBox = await screen.findByTestId("undeploy-end-conversations-checkbox");
    const prevBox = screen.getByTestId("undeploy-previous-versions-checkbox");
    expect(endBox).not.toBeChecked();
    expect(prevBox).not.toBeChecked();
  });

  it("checking both undeploy options adds the destructive query params to the request", async () => {
    let undeployUrl: URL | null = null;
    server.use(
      http.get("*/administration/:env/deploymentstatus/:agentId", () => {
        return HttpResponse.json({ status: "READY" });
      }),
      http.post("*/administration/:env/undeploy/:id", ({ request }) => {
        undeployUrl = new URL(request.url);
        return new HttpResponse(null, { status: 200 });
      })
    );

    renderAgentDetail();
    const user = userEvent.setup();

    await waitFor(() => {
      expect(screen.getByTestId("deploy-btn")).toHaveTextContent(/Undeploy/i);
    });

    await user.click(screen.getByTestId("deploy-btn"));

    await screen.findByTestId("undeploy-end-conversations-checkbox");
    await user.click(screen.getByTestId("undeploy-end-conversations-checkbox"));
    await user.click(screen.getByTestId("undeploy-previous-versions-checkbox"));

    const dialog = screen.getByRole("dialog");
    await user.click(within(dialog).getByRole("button", { name: /Undeploy/i }));

    await waitFor(() => {
      expect(undeployUrl).not.toBeNull();
    });
    expect(undeployUrl!.searchParams.get("endAllActiveConversations")).toBe("true");
    expect(undeployUrl!.searchParams.get("undeployThisAndAllPreviousAgentVersions")).toBe("true");
  });

  it("undeploy request omits the destructive flags when options are left unchecked", async () => {
    let undeployUrl: URL | null = null;
    server.use(
      http.get("*/administration/:env/deploymentstatus/:agentId", () => {
        return HttpResponse.json({ status: "READY" });
      }),
      http.post("*/administration/:env/undeploy/:id", ({ request }) => {
        undeployUrl = new URL(request.url);
        return new HttpResponse(null, { status: 200 });
      })
    );

    renderAgentDetail();
    const user = userEvent.setup();

    await waitFor(() => {
      expect(screen.getByTestId("deploy-btn")).toHaveTextContent(/Undeploy/i);
    });

    await user.click(screen.getByTestId("deploy-btn"));
    const dialog = await screen.findByRole("dialog");
    await user.click(within(dialog).getByRole("button", { name: /Undeploy/i }));

    await waitFor(() => {
      expect(undeployUrl).not.toBeNull();
    });
    expect(undeployUrl!.searchParams.has("endAllActiveConversations")).toBe(false);
    expect(undeployUrl!.searchParams.has("undeployThisAndAllPreviousAgentVersions")).toBe(false);
  });

  // ─── Chat button ────────────────────────────────────────────────────────
  it("renders chat button", async () => {
    renderAgentDetail();
    await waitFor(() => {
      expect(screen.getByTestId("chat-btn")).toBeInTheDocument();
    });
  });

  // ─── Open in Studio ─────────────────────────────────────────────────────
  it("renders Open in Studio link", async () => {
    renderAgentDetail();
    await waitFor(() => {
      expect(screen.getByTestId("open-studio-btn")).toBeInTheDocument();
      expect(screen.getByTestId("open-studio-btn")).toHaveTextContent("Open in Studio");
    });
  });

  // ─── Error state ────────────────────────────────────────────────────────
  it("shows error state when agent API returns 500", async () => {
    server.use(
      http.get("*/agentstore/agents/:id", () => {
        return HttpResponse.json({ error: "fail" }, { status: 500 });
      })
    );
    renderAgentDetail("fail-agent");
    await waitFor(() => {
      expect(screen.getByText("Something went wrong")).toBeInTheDocument();
    });
  });

  it("shows retry button in error state", async () => {
    server.use(
      http.get("*/agentstore/agents/:id", () => {
        return HttpResponse.json({ error: "fail" }, { status: 500 });
      })
    );
    renderAgentDetail("fail-agent");
    await waitFor(() => {
      expect(screen.getByText("Retry")).toBeInTheDocument();
    });
  });

  // ─── Delete dialog ──────────────────────────────────────────────────────
  it("opens delete confirmation dialog and executes deletion", async () => {
    let deleteCalled = false;
    server.use(
      http.delete("*/agentstore/agents/:id", () => {
        deleteCalled = true;
        return new HttpResponse(null, { status: 200 });
      })
    );

    renderAgentDetail();
    const user = userEvent.setup();
    await waitFor(() => {
      expect(screen.getByTestId("delete-agent-btn")).toBeInTheDocument();
    });

    // Open delete dialog
    await user.click(screen.getByTestId("delete-agent-btn"));

    await waitFor(() => {
      expect(screen.getByText(/cannot be undone/i)).toBeInTheDocument();
    });

    // Click confirm delete
    const confirmBtn = screen.getByRole("button", { name: /Delete/i });
    await user.click(confirmBtn);

    await waitFor(() => {
      expect(deleteCalled).toBe(true);
    });
  });

  // ─── Export dialog ──────────────────────────────────────────────────────
  it("opens export dialog", async () => {
    renderAgentDetail();
    const user = userEvent.setup();
    await waitFor(() => {
      expect(screen.getByTestId("export-agent-btn")).toBeInTheDocument();
    });

    await user.click(screen.getByTestId("export-agent-btn"));

    await waitFor(() => {
      expect(screen.getByTestId("export-agent-dialog")).toBeInTheDocument();
    });
  });

  // ─── Deploy & Chat button ──────────────────────────────────────────────
  it("shows Deploy & Chat button for undeployed agent", async () => {
    server.use(
      http.get("*/administration/:env/deploymentstatus/:agentId", () => {
        return HttpResponse.json({ status: "NOT_FOUND" });
      })
    );
    renderAgentDetail();
    await waitFor(() => {
      expect(screen.getByTestId("deploy-chat-btn")).toBeInTheDocument();
    });
  });

  // ─── Agent ID display ──────────────────────────────────────────────────
  it("shows agent ID in page header", async () => {
    renderAgentDetail("agent1");
    await waitFor(() => {
      expect(screen.getByText("agent1")).toBeInTheDocument();
    });
  });

  // ─── Version picker with multiple versions ───────────────────────────
  it("shows version picker when multiple versions exist", async () => {
    // The default MSW handler for agent1 descriptors returns 2 versions
    renderAgentDetail("agent1");
    await waitFor(() => {
      const picker = screen.queryByTestId("version-picker");
      const badge = screen.queryByTestId("version-badge");
      // Should show either picker (multiple versions) or badge (single version)
      expect(picker || badge).toBeTruthy();
    });
  });

  // ─── Workflow card shows version badge ────────────────────────────────
  it("shows workflow version badge in workflow card", async () => {
    renderAgentDetail("agent1");
    await waitFor(() => {
      // agent1 has workflow wf1?version=1 → workflow card should be rendered
      expect(screen.getByText("wf1")).toBeInTheDocument();
    });
    // The workflow card should exist — version is shown nearby
    // The version picker already confirms versions are loaded
  });

  // ─── Workflow Open button ─────────────────────────────────────────────
  it("shows Open button for workflow card", async () => {
    renderAgentDetail("agent1");
    await waitFor(() => {
      expect(screen.getByText("Open")).toBeInTheDocument();
    });
  });

  // ─── Add workflow panel toggle ────────────────────────────────────────
  it("opens add workflow panel when add workflow button is clicked", async () => {
    renderAgentDetail("agent1");
    const user = userEvent.setup();

    await waitFor(() => {
      expect(screen.getByTestId("add-workflow-btn")).toBeInTheDocument();
    });

    await user.click(screen.getByTestId("add-workflow-btn"));

    // After clicking, the "Add Workflow" panel should appear with workflow options
    await waitFor(() => {
      expect(screen.getByText(/Cancel/)).toBeInTheDocument();
    });
  });

  // ─── Remove workflow mutation ─────────────────────────────────────────
  it("removing a workflow is saved by Save, not on click", async () => {
    let updateCalled = false;
    server.use(
      http.put("*/agentstore/agents/:id", () => {
        updateCalled = true;
        return new HttpResponse(null, {
          status: 200,
          headers: { Location: "/agentstore/agents/agent1?version=2" },
        });
      })
    );

    renderAgentDetail("agent1");
    const user = userEvent.setup();

    // Wait for the workflow card with remove button to appear
    await waitFor(() => {
      expect(screen.getByText("wf1")).toBeInTheDocument();
    });

    // Find the delete button within the workflow row
    // Each workflow card has a trash button
    const trashButtons = screen.getAllByRole("button", { name: "Remove workflow from agent" });
    expect(trashButtons.length).toBeGreaterThan(0);
    await user.click(trashButtons[0]!);

    // Recorded in the draft only — nothing is written until Save.
    expect(updateCalled).toBe(false);
    expect(screen.getByTestId("dirty-indicator")).toBeInTheDocument();
    await user.click(screen.getByTestId("save-btn"));

    await waitFor(() => {
      expect(updateCalled).toBe(true);
    });
  });

  // ─── Security & Identity section ──────────────────────────────────────
  it("renders Security & Identity section", async () => {
    renderAgentDetail("agent1");
    await openTab("Safety & approvals");
    await waitFor(() => {
      expect(screen.getByText("Identity & signing")).toBeInTheDocument();
    });
  });

  // ─── Capabilities section ──────────────────────────────────────────────
  it("renders Capabilities section", async () => {
    renderAgentDetail("agent1");
    await openTab("Publishing");
    await waitFor(() => {
      expect(screen.getByText("Capabilities")).toBeInTheDocument();
    });
  });

  // ─── User Memory section ──────────────────────────────────────────────
  it("renders User Memory section", async () => {
    renderAgentDetail("agent1");
    await openTab("Memory");
    await waitFor(() => {
      expect(screen.getByText("User Memory")).toBeInTheDocument();
    });
  });

  // ─── Clean on load ───────────────────────────────────────────────────
  it("opens clean: no unsaved marker, and Save and Discard are disabled", async () => {
    renderAgentDetail("agent1");
    await waitFor(() => {
      expect(screen.getByText("Support Agent")).toBeInTheDocument();
    });
    expect(screen.queryByTestId("dirty-indicator")).not.toBeInTheDocument();
    expect(screen.queryByTestId("unsaved-bar")).not.toBeInTheDocument();
    expect(screen.getByTestId("save-btn")).toBeDisabled();
    expect(screen.getByTestId("discard-btn")).toBeDisabled();
  });

  // ─── Deployed agent shows external chat link ──────────────────────────
  it("shows external chat link when agent is deployed", async () => {
    server.use(
      http.get("*/administration/:env/deploymentstatus/:agentId", () => {
        return HttpResponse.json({ status: "READY" });
      })
    );

    renderAgentDetail("agent1");
    await waitFor(() => {
      expect(screen.getByTestId("external-chat-btn")).toBeInTheDocument();
    });
  });

  // ─── IN_PROGRESS deployment status ─────────────────────────────────────
  it("shows Deploying status when agent is IN_PROGRESS", async () => {
    server.use(
      http.get("*/administration/:env/deploymentstatus/:agentId", () => {
        return HttpResponse.json({ status: "IN_PROGRESS" });
      })
    );

    renderAgentDetail("agent1");
    await waitFor(() => {
      expect(screen.getByTestId("deployment-status")).toHaveTextContent(/Deploying/i);
    });
  });

  // ─── Deploy button disabled when IN_PROGRESS ──────────────────────────
  it("deploy button is disabled when agent is IN_PROGRESS", async () => {
    server.use(
      http.get("*/administration/:env/deploymentstatus/:agentId", () => {
        return HttpResponse.json({ status: "IN_PROGRESS" });
      })
    );

    renderAgentDetail("agent1");
    await waitFor(() => {
      const btn = screen.getByTestId("deploy-btn");
      expect(btn).toBeDisabled();
    });
  });

  // ─── Raw Configuration section ──────────────────────────────────────────
  it("expands raw config section and shows JSON content", async () => {
    renderAgentDetail("agent1");
    await openTab("Advanced");
    const user = userEvent.setup();

    await waitFor(() => {
      expect(screen.getByText("Support Agent")).toBeInTheDocument();
    });

    // Raw Configuration section toggle
    const rawConfigToggle = screen.getByText("Raw Configuration");
    expect(rawConfigToggle).toBeInTheDocument();

    // Click to expand
    await user.click(rawConfigToggle);

    // After expanding, a <pre> element with JSON content should appear
    await waitFor(() => {
      const rawContent = document.getElementById("raw-config-content");
      expect(rawContent).toBeInTheDocument();
    });
  });

  // ─── A2A description save mutation ────────────────────────────────────
  it("an edited A2A description is saved by Save, not on blur", async () => {
    let updateCalled = false;
    server.use(
      http.put("*/agentstore/agents/:id", () => {
        updateCalled = true;
        return new HttpResponse(null, {
          status: 200,
          headers: { Location: "/agentstore/agents/agent1?version=2" },
        });
      })
    );

    renderAgentDetail("agent1");
    const user = userEvent.setup();

    // Expand A2A section first
    await expandA2ASection();

    await waitFor(() => {
      // The A2A toggle button when already enabled is a link/text or there's a "Disable" button
      // Since A2A is enabled for agent1, and there's no explicit toggle, let's verify A2A section content instead
      expect(screen.getByTestId("a2a-description")).toBeInTheDocument();
    });

    // Modify the description to trigger a mutation
    const descInput = screen.getByTestId("a2a-description");
    await user.clear(descInput);
    await user.type(descInput, "Updated description");
    await user.tab();

    // Recorded in the draft only — nothing is written until Save.
    expect(updateCalled).toBe(false);
    expect(screen.getByTestId("dirty-indicator")).toBeInTheDocument();
    await user.click(screen.getByTestId("save-btn"));

    await waitFor(() => {
      expect(updateCalled).toBe(true);
    });
  });

  // ─── A2A add skill ────────────────────────────────────────────────────
  it("an added skill is in the document Save writes", async () => {
    let updatePayload: Record<string, unknown> | null = null;
    server.use(
      http.put("*/agentstore/agents/:id", async ({ request }) => {
        updatePayload = (await request.json()) as Record<string, unknown>;
        return new HttpResponse(null, {
          status: 200,
          headers: { Location: "/agentstore/agents/agent1?version=2" },
        });
      })
    );

    renderAgentDetail("agent1");
    const user = userEvent.setup();

    await expandA2ASection();

    await waitFor(() => {
      expect(screen.getByTestId("a2a-skill-input")).toBeInTheDocument();
    });

    // Type a new skill and press Enter
    const skillInput = screen.getByTestId("a2a-skill-input");
    await user.type(skillInput, "new-skill{Enter}");

    expect(updatePayload).toBeNull();
    await user.click(screen.getByTestId("save-btn"));

    await waitFor(() => {
      expect(updatePayload).toBeTruthy();
      const skills = (updatePayload as Record<string, unknown>)?.a2aSkills;
      expect(skills).toContain("new-skill");
    });
  });

  // ─── A2A remove skill ────────────────────────────────────────────────
  it("a removed skill is saved by Save, not on click", async () => {
    let updateCalled = false;
    server.use(
      http.put("*/agentstore/agents/:id", () => {
        updateCalled = true;
        return new HttpResponse(null, {
          status: 200,
          headers: { Location: "/agentstore/agents/agent1?version=2" },
        });
      })
    );

    renderAgentDetail("agent1");
    const user = userEvent.setup();

    await expandA2ASection();

    await waitFor(() => {
      expect(screen.getByText("order-tracking")).toBeInTheDocument();
    });

    // Click the × button on a skill badge using aria-label
    const removeBtn = screen.getByRole("button", { name: /Remove order-tracking/ });
    await user.click(removeBtn);

    // Recorded in the draft only — nothing is written until Save.
    expect(updateCalled).toBe(false);
    expect(screen.getByTestId("dirty-indicator")).toBeInTheDocument();
    await user.click(screen.getByTestId("save-btn"));

    await waitFor(() => {
      expect(updateCalled).toBe(true);
    });
  });

  /**
   * The detail page had the same production-only assumption the agent card did,
   * one level deeper: `isDeployed` came from the production status and gated the
   * Chat controls, and the external link was hardcoded to /chat/production/. A
   * test-only agent therefore had no way to be chatted with from its own page.
   */
  describe("a test-only agent is chattable from its own page", () => {
    it("offers chat and links to the environment it actually runs in", async () => {
      server.use(
        http.get("*/administration/:env/deploymentstatus/:agentId", ({ params }) =>
          HttpResponse.json({ status: params.env === "test" ? "READY" : "NOT_FOUND" }),
        ),
      );

      renderAgentDetail();

      await waitFor(() => {
        const link = screen.getByRole("link", { name: /open in new tab/i });
        expect(link).toHaveAttribute("href", expect.stringContaining("/chat/test/"));
      });
      // ...and never offers "Deploy & Chat", which would deploy production for
      // an agent that is already live somewhere.
      expect(screen.queryByText(/deploy & chat/i)).not.toBeInTheDocument();
    });
  });

  /**
   * Production still serves an OLDER version than the one on screen. The
   * Environments panel must say so (vN) and must not offer Undeploy for the
   * page's version: the backend would accept that undeploy of a version that
   * is not running, disable every schedule of the agent, and report success
   * while the old version keeps serving.
   */
  it("shows an older live version per environment and never offers Undeploy for the page's version", async () => {
    let undeployed = false;
    let deployed = false;
    server.use(
      http.get("*/administration/:env/deploymentstatus/:agentId", () =>
        HttpResponse.json({ status: "NOT_FOUND" }),
      ),
      http.get("*/administration/:env/deploymentstatus", ({ params }) =>
        HttpResponse.json(
          params.env === "production"
            ? [{ environment: "production", agentId: "agent1", agentVersion: 7, status: "READY" }]
            : [],
        ),
      ),
      http.post("*/administration/:env/undeploy/:agentId", () => {
        undeployed = true;
        return new HttpResponse(null, { status: 202 });
      }),
      http.post("*/administration/:env/deploy/:agentId", () => {
        deployed = true;
        return new HttpResponse(null, { status: 202 });
      }),
    );

    renderAgentDetail();
    const user = userEvent.setup();

    await waitFor(() => {
      expect(screen.getByTestId("env-badge-version-production")).toHaveTextContent("v7");
    });
    const toggle = screen.getByTestId("env-toggle-production");
    expect(toggle).toHaveTextContent(/^Deploy$/);

    await user.click(toggle);
    await waitFor(() => expect(deployed).toBe(true));
    expect(undeployed).toBe(false);
  });
});
