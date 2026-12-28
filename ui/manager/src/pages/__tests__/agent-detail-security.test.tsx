import { beforeEach, describe, expect, it, vi } from "vitest";
import { fireEvent, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { render } from "@testing-library/react";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { ThemeProvider } from "@eddi/ui";
import { SecurityIdentitySection } from "@/components/editors/agent-config-sections";
import type { Agent } from "@eddi/app-kit/lib/api/agents";
import { server } from "@eddi/app-kit/test/mocks/server";
import { renderPage } from "@eddi/app-kit/test/test-utils";
import { AgentDetailPage } from "@/pages/agent-detail";
import { http, HttpResponse } from "msw";
import { AuthContext, GUEST_CONTEXT, type AuthContextValue } from "@eddi/app-kit/components/auth/auth-context";
import { MemoryRouter, Route, Routes, useNavigate } from "react-router-dom";
import { openTab } from "./open-tab";

/** The page's draft setter; a section only ever reports an edit through it. */
const onChange = vi.fn();

function renderSection(agentOverrides: Partial<Agent> = {}) {
  const queryClient = new QueryClient({
    defaultOptions: {
      queries: { retry: false },
      mutations: { retry: false },
    },
  });

  const agent: Agent = {
    workflows: [],
    security: {
      signInterAgentMessages: false,
      requirePeerVerification: false,
    },
    ...agentOverrides,
  };

  return render(
    <QueryClientProvider client={queryClient}>
      <ThemeProvider defaultTheme="light" storageKey="eddi-theme-test-security">
        <SecurityIdentitySection agent={agent} onChange={onChange} />
      </ThemeProvider>
    </QueryClientProvider>,
  );
}

describe("SecurityIdentitySection — Flag UX", () => {
  beforeEach(() => onChange.mockReset());

  it("renders the section header", async () => {
    renderSection();
    await waitFor(() => {
      expect(screen.getByText(/Identity & signing/i)).toBeInTheDocument();
    });
  });

  it("renders the two flags the backend has", async () => {
    const user = userEvent.setup();
    renderSection();
    await user.click(screen.getByText(/Identity & signing/i));

    await waitFor(() => {
      expect(screen.getByTestId("security-flag-signInterAgentMessages")).toBeInTheDocument();
      expect(screen.getByTestId("security-flag-requirePeerVerification")).toBeInTheDocument();
    });
    expect(screen.queryByTestId("security-flag-signMcpInvocations")).not.toBeInTheDocument();
  });

  it("does NOT show the warning when no flags are enabled", async () => {
    const user = userEvent.setup();
    renderSection();
    await user.click(screen.getByText(/Identity & signing/i));

    await waitFor(() => {
      expect(screen.getByTestId("security-toggles")).toBeInTheDocument();
    });

    expect(screen.queryByTestId("security-flag-warning")).not.toBeInTheDocument();
  });

  it("warns when signing is on and the agent has no key", async () => {
    renderSection({ security: { signInterAgentMessages: true, requirePeerVerification: false } });

    await waitFor(() => {
      expect(screen.getByTestId("security-flag-warning")).toBeInTheDocument();
      expect(screen.getByText(/no usable signing key .*, so a save with signing on is refused/i)).toBeInTheDocument();
    });
  });

  it("does not warn for peer verification alone: it needs no key of the agent's own", async () => {
    renderSection({ security: { signInterAgentMessages: false, requirePeerVerification: true } });

    await waitFor(() => {
      expect(screen.getByTestId("security-toggles")).toBeInTheDocument();
    });
    expect(screen.queryByTestId("security-flag-warning")).not.toBeInTheDocument();
  });

  it("turning a flag on records the edit without saving", async () => {
    let updateCalled = false;
    server.use(
      http.put("*/agentstore/agents/:id", () => {
        updateCalled = true;
        return new HttpResponse(null, {
          status: 200,
          headers: { Location: "/agentstore/agents/agent-test?version=2" },
        });
      })
    );

    const user = userEvent.setup();
    renderSection();
    await user.click(screen.getByText(/Identity & signing/i));

    await waitFor(() => {
      expect(screen.getByTestId("security-flag-signInterAgentMessages")).toBeInTheDocument();
    });
    await user.click(screen.getByTestId("security-flag-signInterAgentMessages"));

    // Recorded in the draft — and not written: saving is the page's Save.
    expect(onChange).toHaveBeenCalledWith(
      expect.objectContaining({ security: expect.objectContaining({ signInterAgentMessages: true }) }),
    );
    expect(updateCalled).toBe(false);
  });

  it("renders identity fields when expanded", async () => {
    const user = userEvent.setup();
    renderSection();
    await user.click(screen.getByText(/Identity & signing/i));

    await waitFor(() => {
      expect(screen.getByTestId("identity-section")).toBeInTheDocument();
      expect(screen.getByText("Cryptographic Identity")).toBeInTheDocument();
    });
  });
});

describe("AgentDetailPage — Generate signing key", () => {
  // The key lands as a new version the page then follows; an edit made while
  // the request is in flight would build a draft on the version before it.
  it("locks the editable sections while a key request is in flight", async () => {
    let release!: () => void;
    const released = new Promise<void>((resolve) => (release = resolve));
    server.use(
      http.post("*/agentstore/agents/:id/signing-keys", async () => {
        await released;
        return HttpResponse.json(
          { version: 2, publicKeyB64: "MCowBQYDK2VwAyEAnewKey", validFromMs: 1, validUntilMs: 0 },
          { status: 200, headers: { Location: "eddi://ai.labs.agent/agentstore/agents/agent1?version=9" } },
        );
      }),
    );
    const user = userEvent.setup();
    renderPage("/manage/agentview/agent1", <AgentDetailPage />, "/manage/agentview/:id");
    await openTab("Safety & approvals");

    const button = await screen.findByTestId("generate-signing-key");
    await waitFor(() => expect(button).toBeEnabled());
    expect(screen.getByTestId("agent-config-sections")).toBeEnabled();
    await user.click(button);

    await waitFor(() => expect(screen.getByTestId("agent-config-sections")).toBeDisabled());
    release();
    await waitFor(() => expect(screen.getByTestId("agent-config-sections")).toBeEnabled());
  });

  it("closes an open revoke dialog when the page moves to another agent", async () => {
    let revoked = false;
    server.use(
      http.post("*/agentstore/agents/:id/signing-keys/:keyVersion/revoke", () => {
        revoked = true;
        return HttpResponse.json({}, { status: 500 });
      }),
    );
    function GoToAgent2() {
      const navigate = useNavigate();
      return <button type="button" data-testid="go-agent2" onClick={() => navigate("/manage/agentview/agent2")} />;
    }
    const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false }, mutations: { retry: false } } });
    render(
      <MemoryRouter initialEntries={["/manage/agentview/agent1"]}>
        <QueryClientProvider client={queryClient}>
          <ThemeProvider defaultTheme="light" storageKey="eddi-theme-test-security-dialog">
            <GoToAgent2 />
            <Routes>
              <Route path="/manage/agentview/:id" element={<AgentDetailPage />} />
            </Routes>
          </ThemeProvider>
        </QueryClientProvider>
      </MemoryRouter>,
    );
    const user = userEvent.setup();
    await openTab("Safety & approvals");

    const revoke = await screen.findByTestId("revoke-signing-key-1");
    await waitFor(() => expect(revoke).toBeEnabled());
    await user.click(revoke);
    expect(await screen.findByRole("dialog")).toBeInTheDocument();
    // A modal blocks pointer events outside it; navigation from elsewhere (the
    // browser's back button) is what this stands in for.
    fireEvent.click(screen.getByTestId("go-agent2"));

    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
    expect(revoked).toBe(false);
  });

  it("does not move another agent's page to the version a key request created", async () => {
    let release!: () => void;
    const released = new Promise<void>((resolve) => (release = resolve));
    let answered = false;
    const loaded: string[] = [];
    server.use(
      http.post("*/agentstore/agents/:id/signing-keys", async () => {
        await released;
        answered = true;
        return HttpResponse.json(
          { version: 2, publicKeyB64: "MCowBQYDK2VwAyEAnewKey", validFromMs: 1, validUntilMs: 0 },
          { status: 200, headers: { Location: "eddi://ai.labs.agent/agentstore/agents/agent1?version=9" } },
        );
      }),
      http.get("*/agentstore/agents/:id", ({ request, params }) => {
        const version = new URL(request.url).searchParams.get("version");
        if (version) loaded.push(`${params.id}@${version}`);
      }),
    );
    function GoToAgent2() {
      const navigate = useNavigate();
      return <button type="button" data-testid="go-agent2" onClick={() => navigate("/manage/agentview/agent2")} />;
    }
    const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false }, mutations: { retry: false } } });
    render(
      <MemoryRouter initialEntries={["/manage/agentview/agent1"]}>
        <QueryClientProvider client={queryClient}>
          <ThemeProvider defaultTheme="light" storageKey="eddi-theme-test-security-nav">
            <GoToAgent2 />
            <Routes>
              <Route path="/manage/agentview/:id" element={<AgentDetailPage />} />
            </Routes>
          </ThemeProvider>
        </QueryClientProvider>
      </MemoryRouter>,
    );
    const user = userEvent.setup();
    await openTab("Safety & approvals");

    const button = await screen.findByTestId("generate-signing-key");
    await waitFor(() => expect(button).toBeEnabled());
    await user.click(button);
    await user.click(screen.getByTestId("go-agent2"));
    await waitFor(() => expect(loaded.some((l) => l.startsWith("agent2@"))).toBe(true));
    release();
    await waitFor(() => expect(answered).toBe(true));

    // Give a wrongly applied setVersion(9) the chance to fetch it.
    await new Promise((resolve) => setTimeout(resolve, 50));
    expect(loaded).not.toContain("agent2@9");
  });

  it("generates a key for the version on screen, then follows the version the key was saved as", async () => {
    let postedVersion: string | null = null;
    const loadedVersions: string[] = [];
    server.use(
      http.post("*/agentstore/agents/:id/signing-keys", ({ request }) => {
        postedVersion = new URL(request.url).searchParams.get("version");
        return HttpResponse.json(
          { version: 2, publicKeyB64: "MCowBQYDK2VwAyEAnewKey", validFromMs: 1, validUntilMs: 0 },
          { status: 200, headers: { Location: "eddi://ai.labs.agent/agentstore/agents/agent1?version=9" } },
        );
      }),
      // Records which versions the page loads, then falls through to the default handler.
      http.get("*/agentstore/agents/:id", ({ request }) => {
        const version = new URL(request.url).searchParams.get("version");
        if (version) loadedVersions.push(version);
      }),
    );
    const user = userEvent.setup();
    renderPage("/manage/agentview/agent1", <AgentDetailPage />, "/manage/agentview/:id");
    await openTab("Safety & approvals");

    const button = await screen.findByTestId("generate-signing-key");
    await waitFor(() => expect(button).toBeEnabled());
    const versionOnScreen = loadedVersions[loadedVersions.length - 1];
    await user.click(button);

    await waitFor(() => expect(postedVersion).toBe(versionOnScreen));
    await waitFor(() => expect(loadedVersions).toContain("9"));
  });

  it("revokes a key after confirmation, for the version on screen, then follows the version that records it", async () => {
    let revokeUrl: URL | null = null;
    const loadedVersions: string[] = [];
    server.use(
      http.post("*/agentstore/agents/:id/signing-keys/:keyVersion/revoke", ({ request }) => {
        revokeUrl = new URL(request.url);
        return HttpResponse.json(
          { version: 1, publicKeyB64: "MCowBQYDK2VwAyEAexampleKey1234567890abcdef", validFromMs: 1, validUntilMs: 0, revoked: true },
          { status: 200, headers: { Location: "eddi://ai.labs.agent/agentstore/agents/agent1?version=12" } },
        );
      }),
      http.get("*/agentstore/agents/:id", ({ request }) => {
        const version = new URL(request.url).searchParams.get("version");
        if (version) loadedVersions.push(version);
      }),
    );
    const user = userEvent.setup();
    renderPage("/manage/agentview/agent1", <AgentDetailPage />, "/manage/agentview/:id");
    await openTab("Safety & approvals");

    const revoke = await screen.findByTestId("revoke-signing-key-1");
    await waitFor(() => expect(revoke).toBeEnabled());
    const versionOnScreen = loadedVersions[loadedVersions.length - 1];
    await user.click(revoke);
    // Nothing is sent before the admin confirms: revocation cannot be undone.
    expect(revokeUrl).toBeNull();
    await user.click(within(await screen.findByRole("dialog")).getByRole("button", { name: "Revoke" }));

    await waitFor(() => expect(revokeUrl?.pathname).toMatch(/\/agentstore\/agents\/agent1\/signing-keys\/1\/revoke$/));
    expect(revokeUrl!.searchParams.get("version")).toBe(versionOnScreen);
    await waitFor(() => expect(loadedVersions).toContain("12"));
  });
});

/**
 * The signing-key endpoints are eddi-admin only. Without the page-level gate a
 * user whose token shows EDDI roles but not eddi-admin was offered buttons that
 * always answer 403 — and no test noticed when the gate went.
 */
describe("AgentDetailPage — signing-key buttons for a known non-admin", () => {
  function as(roles: string[]): AuthContextValue {
    return { ...GUEST_CONTEXT, method: "keycloak", roles, user: null };
  }

  it.each([["eddi-editor"], ["eddi-viewer"]])("offers %s neither Generate nor Revoke", async (role) => {
    renderPage(
      "/manage/agentview/agent1",
      <AuthContext.Provider value={as([role])}>
        <AgentDetailPage />
      </AuthContext.Provider>,
      "/manage/agentview/:id",
    );
    await openTab("Safety & approvals");

    // The identity, with its key, is on screen ...
    expect(await screen.findByTestId("identity-section")).toBeInTheDocument();
    expect(screen.getByText(/Key v1/)).toBeInTheDocument();
    // ... and nothing that would call an admin-only endpoint.
    expect(screen.queryByTestId("generate-signing-key")).not.toBeInTheDocument();
    expect(screen.queryByTestId("revoke-signing-key-1")).not.toBeInTheDocument();
  });

  it("offers an admin both", async () => {
    renderPage(
      "/manage/agentview/agent1",
      <AuthContext.Provider value={as(["eddi-admin"])}>
        <AgentDetailPage />
      </AuthContext.Provider>,
      "/manage/agentview/:id",
    );
    await openTab("Safety & approvals");

    expect(await screen.findByTestId("generate-signing-key")).toBeInTheDocument();
    expect(screen.getByTestId("revoke-signing-key-1")).toBeInTheDocument();
  });
});
