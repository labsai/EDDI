import { describe, it, expect, vi, beforeAll, beforeEach } from "vitest";
import { screen, waitFor } from "@testing-library/react";
import { http, HttpResponse } from "msw";
import { server } from "@eddi/app-kit/test/mocks/server";
import { renderWithProviders } from "@eddi/app-kit/test/test-utils";
import { AuthContext, GUEST_CONTEXT, type AuthContextValue } from "@eddi/app-kit/components/auth/auth-context";
import { CommandPalette } from "@/components/shared/command-palette";
import { useCommandPalette } from "@/hooks/use-command-palette";

beforeAll(() => {
  global.ResizeObserver = class {
    observe() {}
    unobserve() {}
    disconnect() {}
  };
  Element.prototype.scrollIntoView = vi.fn();
});

function as(roles: string[]): AuthContextValue {
  return { ...GUEST_CONTEXT, method: "keycloak", roles, user: null };
}

function renderPalette(auth: AuthContextValue) {
  return renderWithProviders(
    <AuthContext.Provider value={auth}>
      <CommandPalette />
    </AuthContext.Provider>,
  );
}

/**
 * Recents live in localStorage per browser, not per user: a page opened in an
 * admin session was offered to the next user who signed in as an editor.
 */
describe("CommandPalette recents are role-aware", () => {
  beforeEach(() => {
    useCommandPalette.setState({
      isOpen: true,
      recentPages: [
        { path: "/manage/audit", label: "Audit Trail" },
        { path: "/manage/agents", label: "Agents" },
      ],
    });
  });

  it("does not offer a recent admin-only screen to an editor", () => {
    renderPalette(as(["eddi-editor"]));
    const recent = screen.getAllByRole("option").map((o) => o.getAttribute("data-value") ?? o.textContent ?? "");
    expect(recent.some((v) => v.includes("/manage/audit"))).toBe(false);
    expect(recent.some((v) => v.includes("recent") && v.includes("/manage/agents"))).toBe(true);
  });

  it("still offers it to an admin", () => {
    renderPalette(as(["eddi-admin"]));
    const recent = screen.getAllByRole("option").map((o) => o.getAttribute("data-value") ?? o.textContent ?? "");
    expect(recent.some((v) => v.includes("recent") && v.includes("/manage/audit"))).toBe(true);
  });
});

describe("CommandPalette quick actions are role-aware", () => {
  beforeEach(() => {
    useCommandPalette.setState({ isOpen: true, recentPages: [] });
  });

  it("does not offer Create Agent or Open Chat to a viewer, which cannot open either", () => {
    renderPalette(as(["eddi-viewer", "eddi-user"]));
    expect(screen.queryByTestId("palette-action-create-agent")).not.toBeInTheDocument();
    expect(screen.queryByTestId("palette-action-open-chat")).not.toBeInTheDocument();
    expect(screen.queryByText("Quick Actions")).not.toBeInTheDocument();
  });

  it("offers both to an editor", () => {
    renderPalette(as(["eddi-editor"]));
    expect(screen.getByTestId("palette-action-create-agent")).toBeInTheDocument();
    expect(screen.getByTestId("palette-action-open-chat")).toBeInTheDocument();
  });

  it("asks the agent store for descriptors only for a role that can open the Agents page", async () => {
    const requests: string[] = [];
    server.use(
      http.get("*/agentstore/agents/descriptors", ({ request }) => {
        requests.push(request.url);
        return HttpResponse.json([]);
      }),
    );
    const viewer = renderPalette(as(["eddi-viewer", "eddi-user"]));
    // Give a query that should not run the time it would need to go out.
    await new Promise((r) => setTimeout(r, 400));
    expect(requests).toEqual([]);
    viewer.unmount();

    renderPalette(as(["eddi-editor"]));
    await waitFor(() => expect(requests.length).toBeGreaterThan(0));
  });
});
