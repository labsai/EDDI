import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { render, screen } from "@testing-library/react";
import { RouterProvider } from "react-router-dom";
import { QueryClient } from "@tanstack/react-query";
import { http, HttpResponse } from "msw";
import Keycloak from "keycloak-js";
import { server } from "@eddi/app-kit/test/mocks/server";
import { createAppRouter } from "@/app-router";

/**
 * The owner report page must never start the Manager's sign-in.
 *
 * A business owner opening `/manage/health-report#<token>` has no account. The
 * Manager's routes sit inside `AppProviders`, whose Keycloak `AuthProvider`
 * initialises with `login-required` — a redirect to the identity provider with
 * the page's address as `redirect_uri`. These tests render the real router with
 * Keycloak configured and assert that the route never constructs or initialises
 * keycloak-js (mocked globally in the shared setup), and that every other route
 * still does.
 */

const TOKEN = "Q".repeat(43);

describe("owner report route", () => {
  let init: ReturnType<typeof vi.spyOn>;

  beforeEach(() => {
    window.__EDDI_AUTH__ = { method: "keycloak", url: "https://idp.example", realm: "eddi", clientId: "eddi-frontend" };
    init = vi.spyOn(Keycloak.prototype, "init");
    server.use(
      http.get("*/health/reports/:token", () =>
        HttpResponse.json({
          agentName: "Support Bot", period: null, baseline: null, status: "HEALTHY", reasons: [], preset: "support",
          generatedAt: null, dataThrough: null, sections: {}, checks: [], expiresAt: null,
          brand: { productName: "Acme", tagline: null, poweredBy: false, logoUrl: null, primaryColor: null },
        }),
      ),
    );
  });

  afterEach(() => {
    delete window.__EDDI_AUTH__;
    init.mockRestore();
    window.history.replaceState({}, "", "/");
  });

  function renderAt(url: string) {
    window.history.replaceState({}, "", url);
    return render(<RouterProvider router={createAppRouter(new QueryClient())} />);
  }

  it("renders /manage/health-report#<token> without starting the Keycloak sign-in", async () => {
    renderAt(`/manage/health-report#${TOKEN}`);

    expect(await screen.findByTestId("owner-report-agent", {}, { timeout: 15_000 })).toHaveTextContent("Support Bot");
    expect(init).not.toHaveBeenCalled();
    expect(screen.queryByTestId("auth-loading")).toBeNull();
  });

  it("keeps a path below it (a mangled link) outside the sign-in too", async () => {
    renderAt(`/manage/health-report/${TOKEN}`);

    // The token is read from the fragment only: a path token is not a link.
    expect(await screen.findByTestId("owner-report-no-token", {}, { timeout: 15_000 })).toBeInTheDocument();
    expect(init).not.toHaveBeenCalled();
  });

  it("still signs in on every other Manager route (the control for the cases above)", async () => {
    renderAt("/manage");

    await vi.waitFor(() => expect(init).toHaveBeenCalled());
  });
});
