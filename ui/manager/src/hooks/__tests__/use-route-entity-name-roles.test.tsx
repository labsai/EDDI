import { describe, it, expect } from "vitest";
import { waitFor } from "@testing-library/react";
import { http, HttpResponse } from "msw";
import { renderWithProviders } from "@eddi/app-kit/test/test-utils";
import { server } from "@eddi/app-kit/test/mocks/server";
import { AuthContext, GUEST_CONTEXT, type AuthContextValue } from "@eddi/app-kit/components/auth/auth-context";
import { useRouteEntityName } from "@/hooks/use-route-entity-name";

const AGENT_ID = "aaaaaaaaaaaaaaaaaaaaaaaa";

function as(roles: string[]): AuthContextValue {
  return { ...GUEST_CONTEXT, method: "keycloak", roles, user: null };
}

function Probe() {
  return <span data-testid="name">{useRouteEntityName() ?? ""}</span>;
}

/**
 * The layout looks up the agent's name for the header outside the route gate,
 * so on an agent page a role cannot open it asked the author-only agent store
 * and was answered 403.
 */
describe("useRouteEntityName", () => {
  function track() {
    const requests: string[] = [];
    server.use(
      http.get("*/agentstore/agents/*", ({ request }) => {
        requests.push(request.url);
        return HttpResponse.json(request.url.includes("currentversion") ? 1 : []);
      }),
    );
    return requests;
  }

  it("does not ask the agent store for a role that cannot open the Agents page", async () => {
    const requests = track();
    renderWithProviders(
      <AuthContext.Provider value={as(["eddi-viewer", "eddi-user"])}>
        <Probe />
      </AuthContext.Provider>,
      { initialRoute: `/manage/agentview/${AGENT_ID}` },
    );
    await new Promise((r) => setTimeout(r, 400));
    expect(requests).toEqual([]);
  });

  it("looks the name up for an editor", async () => {
    const requests = track();
    renderWithProviders(
      <AuthContext.Provider value={as(["eddi-editor"])}>
        <Probe />
      </AuthContext.Provider>,
      { initialRoute: `/manage/agentview/${AGENT_ID}` },
    );
    await waitFor(() => expect(requests.length).toBeGreaterThan(0));
  });
});
