import { afterEach, describe, expect, it } from "vitest";
import { fireEvent, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { render } from "@testing-library/react";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { MemoryRouter, Route, Routes } from "react-router-dom";
import { ThemeProvider } from "@eddi/ui";
import { AgentDetailPage } from "@/pages/agent-detail";
import { server } from "@eddi/app-kit/test/mocks/server";
import { http, HttpResponse } from "msw";
import { openTab } from "./open-tab";

function renderPage(agentId = "agent1") {
  const queryClient = new QueryClient({
    defaultOptions: {
      queries: { retry: false },
      mutations: { retry: false },
    },
  });

  return render(
    <MemoryRouter initialEntries={[`/manage/agentview/${agentId}`]}>
      <QueryClientProvider client={queryClient}>
        <ThemeProvider defaultTheme="light" storageKey="eddi-theme-test-sections">
          <Routes>
            <Route
              path="/manage/agentview/:id"
              element={<AgentDetailPage />}
            />
          </Routes>
        </ThemeProvider>
      </QueryClientProvider>
    </MemoryRouter>
  );
}

describe("Agent Detail — Config Sections (Phase 15.4)", () => {
  afterEach(() => {
    server.resetHandlers();
  });

  it("renders the agent detail page with agent name", async () => {
    renderPage();
    await waitFor(() => {
      expect(screen.getByText("Support Agent")).toBeInTheDocument();
    });
  });

  it("renders Security & Identity section header", async () => {
    renderPage();
    await openTab("Safety & approvals");
    await waitFor(() => {
      expect(screen.getByText(/Identity & signing/i)).toBeInTheDocument();
    });
  });

  it("renders Capabilities section header", async () => {
    renderPage();
    await openTab("Publishing");
    await waitFor(() => {
      expect(screen.getByText(/Capabilities/i)).toBeInTheDocument();
    });
  });

  it("renders User Memory section header", async () => {
    renderPage();
    await openTab("Memory");
    await waitFor(() => {
      expect(screen.getByRole("button", { name: /User Memory/i })).toBeInTheDocument();
    });
  });

  // Security section auto-opens because agent.identity.agentDid is set in mock data
  it("renders security toggles (section auto-opens)", async () => {
    renderPage();
    await openTab("Safety & approvals");
    await waitFor(() => {
      expect(screen.getByText("Sign team discussion messages")).toBeInTheDocument();
    });
  });

  // The backend has two security flags; signMcpInvocations was removed there, so
  // the section must not offer a toggle for it.
  it("shows both security toggles and no MCP-signing toggle", async () => {
    renderPage();
    await openTab("Safety & approvals");
    await waitFor(() => {
      expect(screen.getByText("Sign team discussion messages")).toBeInTheDocument();
      expect(screen.getByText("Require peer verification")).toBeInTheDocument();
    });
    expect(screen.queryByText(/Sign MCP invocations/i)).not.toBeInTheDocument();
  });

  it("shows identity fields (section auto-opens)", async () => {
    renderPage();
    await openTab("Safety & approvals");
    await waitFor(() => {
      expect(screen.getByTestId("identity-section")).toBeInTheDocument();
    });
  });

  it("renders capabilities section content when expanded", async () => {
    const user = userEvent.setup();
    renderPage();
    await openTab("Publishing");
    await waitFor(() => {
      expect(screen.getByText(/Capabilities/i)).toBeInTheDocument();
    });

    await user.click(screen.getByText(/Capabilities/i));

    await waitFor(() => {
      expect(screen.getByTestId("capabilities-section")).toBeInTheDocument();
    });
  });

  it("renders user memory section content when expanded", async () => {
    renderPage();
    await openTab("Memory");
    await waitFor(() => {
      expect(screen.getByRole("button", { name: /User Memory/i })).toBeInTheDocument();
    });

    await waitFor(() => {
      expect(screen.getByTestId("user-memory-section")).toBeInTheDocument();
      expect(screen.getByText(/Enable Memory Tools/i)).toBeInTheDocument();
    });
  });

  // ─── Agentic Improvements ─────────────────────────────────────────

  it("renders Session Management section header", async () => {
    renderPage();
    await openTab("Memory");
    await waitFor(() => {
      expect(screen.getByText("Checkpoints")).toBeInTheDocument();
    });
  });

  it("renders auto-snapshot toggle from mock data (enabled)", async () => {
    renderPage();
    await openTab("Memory");
    // Session Management auto-opens because autoSnapshot.enabled is true
    await waitFor(() => {
      expect(screen.getByTestId("auto-snapshot-enabled")).toBeInTheDocument();
    });
    const toggle = screen.getByTestId("auto-snapshot-enabled") as HTMLInputElement;
    expect(toggle.checked).toBe(true);
  });

  it("keeps a stored forking value untouched when another setting is saved", async () => {
    const saved: Record<string, unknown>[] = [];
    server.use(
      http.get("*/agentstore/agents/:id", () =>
        HttpResponse.json({
          workflows: [],
          sessionManagement: { forkingEnabled: true, maxForksPerConversation: 3, autoSnapshot: { enabled: true } },
        }),
      ),
      http.put("*/agentstore/agents/:id", async ({ request }) => {
        saved.push((await request.json()) as Record<string, unknown>);
        return new HttpResponse(null, { status: 200, headers: { Location: "/agentstore/agents/agent1?version=2" } });
      }),
    );
    const user = userEvent.setup();
    renderPage();
    await openTab("Memory");
    await user.click(await screen.findByTestId("auto-snapshot-enabled"));
    expect(screen.queryByTestId("forking-enabled")).not.toBeInTheDocument();
    await user.click(screen.getByTestId("save-btn"));
    await waitFor(() => expect(saved).toHaveLength(1));
    expect(saved[0]!.sessionManagement).toMatchObject({ forkingEnabled: true, maxForksPerConversation: 3 });
  });

  it("shows identity section with agentDid from mock data", async () => {
    renderPage();
    await openTab("Safety & approvals");
    await waitFor(() => {
      // Mock data has identity.agentDid = "did:eddi:agent-1"
      expect(screen.getByDisplayValue("did:eddi:agent-1")).toBeInTheDocument();
    });
  });

  // ─── A2A Section Tests ─────────────────────────────────────────

  it("tests full A2A section features", async () => {
    const user = userEvent.setup();
    // Setup MSW to return an agent with A2A enabled
    server.use(
      http.get("*/agentstore/agents/:id", () => {
        return HttpResponse.json({
          a2aEnabled: true,
          a2aSkills: ["translation"],
          description: "My A2A Agent",
          identity: {},
        });
      })
    );

    renderPage("agent-a2a");
    await openTab("Publishing");

    await waitFor(() => {
      expect(screen.getByText(/Agent-to-Agent \(A2A\)/i)).toBeInTheDocument();
    });

    // Expand the section by clicking the button directly
    const a2aBtn = screen.getByRole("button", { name: /Agent-to-Agent/i });
    await user.click(a2aBtn);

    // The section should show Agent Description input because A2A is enabled
    await waitFor(() => {
      expect(screen.getByTestId("a2a-description")).toBeInTheDocument();
    });

    // Check skills
    expect(screen.getByText("translation")).toBeInTheDocument();

    // Toggle Agent Card Preview
    const previewToggle = screen.getByTestId("a2a-card-toggle");
    await user.click(previewToggle);

    await waitFor(() => {
      // The preview should render the JSON containing "translation"
      expect(screen.getByText(/"name": "translation"/)).toBeInTheDocument();
    });

    // Copy URL button should be present — use data-testid for reliable selection
    const rpcCopyBtn = screen.getByTestId("copy-url-rpc");
    expect(rpcCopyBtn).toBeInTheDocument();
  });

  // ─── Mutation verification: A2A toggle calls update API ─────────────────
  it("enabling A2A is saved by Save, not on click", async () => {
    const user = userEvent.setup();
    let updateCalled = false;
    server.use(
      http.get("*/agentstore/agents/:id", () => {
        return HttpResponse.json({
          a2aEnabled: false,
          a2aSkills: [],
          description: "Test agent",
          identity: {},
        });
      }),
      http.put("*/agentstore/agents/:id", () => {
        updateCalled = true;
        return new HttpResponse(null, {
          status: 200,
          headers: { Location: "/agentstore/agents/agent-a2a?version=2" },
        });
      })
    );

    renderPage("agent-a2a-toggle");
    await openTab("Publishing");

    // Expand A2A section
    await waitFor(() => {
      expect(screen.getByText(/Agent-to-Agent \(A2A\)/i)).toBeInTheDocument();
    });
    const a2aBtn = screen.getByRole("button", { name: /Agent-to-Agent/i });
    await user.click(a2aBtn);

    // When A2A is disabled, an "Enable A2A" button appears
    await waitFor(() => {
      expect(screen.getByTestId("enable-a2a-btn")).toBeInTheDocument();
    });

    await user.click(screen.getByTestId("enable-a2a-btn"));

    // Recorded in the draft only — nothing is written until Save.
    expect(updateCalled).toBe(false);
    expect(screen.getByTestId("dirty-indicator")).toBeInTheDocument();
    await user.click(screen.getByTestId("save-btn"));

    await waitFor(() => {
      expect(updateCalled).toBe(true);
    });
  });

  it("refuses to save while the approval-email recipients box is invalid, then saves the list it shows", async () => {
    const user = userEvent.setup();
    const saved: unknown[] = [];
    server.use(
      http.get("*/agentstore/agents/:id", () =>
        HttpResponse.json({
          description: "Test agent",
          identity: {},
          hitlConfig: { timeoutPolicy: "WAIT_INDEFINITELY", notify: { email: { recipients: ["ops@example.com"] } } },
        }),
      ),
      http.put("*/agentstore/agents/:id", async ({ request }) => {
        saved.push(await request.json());
        return new HttpResponse(null, { status: 200, headers: { Location: "/agentstore/agents/agent-hitl?version=2" } });
      }),
    );

    renderPage("agent-hitl");
    await openTab("Safety & approvals");

    const field = await screen.findByTestId("hitl-notify-email-recipients");
    // A valid edit enters the draft; the invalid one after it does not.
    await user.clear(field);
    await user.type(field, "ops@example.com, lead@example.com, not-an-address");
    await user.click(screen.getByTestId("save-btn"));
    expect(saved).toHaveLength(0);

    await user.clear(field);
    await user.type(field, "lead@example.com");
    await user.click(screen.getByTestId("save-btn"));
    await waitFor(() => expect(saved).toHaveLength(1));
    expect(saved[0]).toMatchObject({ hitlConfig: { notify: { email: { recipients: ["lead@example.com"] } } } });
  });

  it("Discard drops an unsavable Slack name kept while the HITL section was collapsed", async () => {
    const user = userEvent.setup();
    server.use(
      http.get("*/agentstore/agents/:id", () =>
        HttpResponse.json({
          description: "Test agent",
          identity: {},
          hitlConfig: { timeoutPolicy: "WAIT_INDEFINITELY", notify: { slack: { integration: "ops-slack" } } },
        }),
      ),
    );
    renderPage("agent-hitl");
    await openTab("Safety & approvals");

    const field = await screen.findByTestId("hitl-notify-slack-integration");
    await user.clear(field);
    await user.type(field, "ops-slack2"); // a valid edit makes the draft dirty
    await user.clear(field);
    await user.type(field, "ops|slack"); // the unsavable one stays in the section
    await user.click(screen.getByTestId("hitl-config-toggle"));
    expect(screen.queryByTestId("hitl-notify-slack-integration")).not.toBeInTheDocument();

    await user.click(screen.getByTestId("discard-btn"));
    await user.click(screen.getByTestId("unsaved-confirm"));
    await waitFor(() => expect(screen.getByTestId("hitl-notify-slack-integration")).toHaveValue("ops-slack"));
  });

  it("an unsavable Slack name counts as an unsaved edit: dirty marker, Discard enabled, and Discard clears it", async () => {
    const user = userEvent.setup();
    server.use(
      http.get("*/agentstore/agents/:id", () =>
        HttpResponse.json({
          description: "Test agent",
          identity: {},
          hitlConfig: { timeoutPolicy: "WAIT_INDEFINITELY", notify: { slack: { integration: "ops-slack" } } },
        }),
      ),
    );
    renderPage("agent-hitl");
    await openTab("Safety & approvals");

    const field = await screen.findByTestId("hitl-notify-slack-integration");
    expect(screen.queryByTestId("dirty-indicator")).not.toBeInTheDocument();
    // One change event, so no valid intermediate name reaches the draft.
    fireEvent.change(field, { target: { value: "ops|slack" } });

    expect(screen.getByTestId("dirty-indicator")).toBeInTheDocument();
    expect(screen.getByTestId("discard-btn")).toBeEnabled();

    await user.click(screen.getByTestId("discard-btn"));
    await user.click(screen.getByTestId("unsaved-confirm"));
    await waitFor(() => expect(screen.queryByTestId("dirty-indicator")).not.toBeInTheDocument());
    expect(screen.getByTestId("hitl-notify-slack-integration")).toHaveValue("ops-slack");
  });

  it("Review changes with only an unsavable HITL value shows a note and no removed lines", async () => {
    const user = userEvent.setup();
    server.use(
      http.get("*/agentstore/agents/:id", () =>
        HttpResponse.json({
          description: "Test agent",
          identity: {},
          hitlConfig: { timeoutPolicy: "WAIT_INDEFINITELY", notify: { slack: { integration: "ops-slack" } } },
        }),
      ),
    );
    renderPage("agent-hitl");
    await openTab("Safety & approvals");

    fireEvent.change(await screen.findByTestId("hitl-notify-slack-integration"), { target: { value: "ops|slack" } });
    await user.click(await screen.findByTestId("review-changes-btn"));

    const dialog = await screen.findByTestId("review-changes-dialog");
    expect(within(dialog).getByTestId("review-pending-hitl-note")).toBeInTheDocument();
    expect(within(dialog).queryAllByTestId("diff-line")).toHaveLength(0);
    expect(within(dialog).getByTestId("diff-identical")).toBeInTheDocument();
  });

  it("Review changes still notes a pending unsavable HITL value when the draft holds other edits", async () => {
    const user = userEvent.setup();
    server.use(
      http.get("*/agentstore/agents/:id", () =>
        HttpResponse.json({
          description: "Test agent",
          identity: {},
          hitlConfig: { timeoutPolicy: "WAIT_INDEFINITELY", notify: { slack: { integration: "ops-slack" } } },
        }),
      ),
    );
    renderPage("agent-hitl");
    await openTab("Safety & approvals");

    const field = await screen.findByTestId("hitl-notify-slack-integration");
    await user.clear(field);
    await user.type(field, "ops-slack2"); // a valid edit: the draft now differs
    await user.clear(field);
    await user.type(field, "ops|slack"); // the unsavable one is not in the draft
    await user.click(await screen.findByTestId("review-changes-btn"));

    const dialog = await screen.findByTestId("review-changes-dialog");
    expect(within(dialog).getByTestId("review-pending-hitl-note")).toBeInTheDocument();
  });
});
