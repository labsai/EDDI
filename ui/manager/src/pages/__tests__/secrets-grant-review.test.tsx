import { beforeEach, describe, expect, it, vi } from "vitest";
import { screen, waitFor } from "@testing-library/react";
import { renderWithProviders, userEvent } from "@eddi/app-kit/test/test-utils";
import { SecretsPage } from "@/pages/secrets";
import { server } from "@eddi/app-kit/test/mocks/server";
import { http, HttpResponse } from "msw";

const toastMock = vi.hoisted(() => ({ success: vi.fn(), error: vi.fn(), info: vi.fn() }));
vi.mock("sonner", () => ({ toast: toastMock }));

function secret(keyName: string, extra: Record<string, unknown> = {}) {
  return {
    tenantId: "default",
    keyName,
    createdAt: "2026-12-01T10:00:00Z",
    lastAccessedAt: null,
    lastRotatedAt: null,
    description: null,
    allowedAgents: ["*"],
    allowedHosts: ["api.example.com"],
    unrestrictedDestination: false,
    ...extra,
  };
}

describe("SecretsPage — a secret whose access needs review", () => {
  beforeEach(() => {
    toastMock.success.mockClear();
    toastMock.error.mockClear();
  });

  it("says so on the row, and one click confirms it", async () => {
    let unverified = true;
    const confirmed: string[] = [];
    let shown: unknown = null;
    server.use(
      http.get("*/secretstore/secrets/default", () =>
        HttpResponse.json([
          secret("changed-key", unverified ? { grantUnverified: true } : {}),
          secret("fine-key"),
        ]),
      ),
      http.post("*/secretstore/secrets/:tenantId/:keyName/grant/accept", async ({ params, request }) => {
        confirmed.push(`${params.tenantId}/${params.keyName}`);
        shown = await request.json();
        unverified = false;
        return HttpResponse.json({ accepted: true });
      }),
    );

    renderWithProviders(<SecretsPage />, { initialRoute: "/manage/secrets" });

    expect(await screen.findByTestId("grant-unverified-changed-key")).toBeInTheDocument();
    expect(screen.queryByTestId("grant-unverified-fine-key")).not.toBeInTheDocument();

    await userEvent.click(screen.getByTestId("confirm-grant-changed-key"));

    await waitFor(() => expect(confirmed).toEqual(["default/changed-key"]));
    // The administrator is told it worked, and not that anything went wrong.
    await waitFor(() => expect(toastMock.success).toHaveBeenCalledWith(expect.stringContaining("changed-key")));
    expect(toastMock.error).not.toHaveBeenCalled();
    // What was on the row is what gets confirmed.
    expect(shown).toEqual({ allowedAgents: ["*"], allowedHosts: ["api.example.com"] });
    // The list is read again, and the notice is gone with the mark.
    await waitFor(() =>
      expect(screen.queryByTestId("grant-unverified-changed-key")).not.toBeInTheDocument(),
    );
  });

  it("does not confirm when the access changed since the row was loaded, and shows the new state", async () => {
    let hosts = ["api.example.com"];
    server.use(
      http.get("*/secretstore/secrets/default", () =>
        HttpResponse.json([secret("changed-key", { grantUnverified: true, allowedHosts: hosts })]),
      ),
      http.post("*/secretstore/secrets/:tenantId/:keyName/grant/accept", () => {
        // Somebody changed the list after this page read it.
        hosts = ["elsewhere.example.net"];
        return HttpResponse.json({ error: "changed", conflict: "grantChanged", allowedAgents: ["*"], allowedHosts: hosts }, { status: 409 });
      }),
    );

    renderWithProviders(<SecretsPage />, { initialRoute: "/manage/secrets" });
    await userEvent.click(await screen.findByTestId("confirm-grant-changed-key"));

    // Still awaiting review, now with the list that is really stored.
    await waitFor(() =>
      expect(screen.getByTestId("allowed-hosts-changed-key")).toHaveTextContent("elsewhere.example.net"),
    );
    expect(screen.getByTestId("grant-unverified-changed-key")).toBeInTheDocument();
    // And the administrator is told that nothing was confirmed.
    await waitFor(() => expect(toastMock.error).toHaveBeenCalledWith(expect.stringContaining("was not confirmed")));
    expect(toastMock.success).not.toHaveBeenCalled();
  });

  it("shows the vault's own instruction when no grant can be confirmed, instead of asking for another review", async () => {
    const wayBack = "No grant can be confirmed right now. Use adopt-master-key.";
    server.use(
      http.get("*/secretstore/secrets/default", () =>
        HttpResponse.json([secret("changed-key", { grantUnverified: true })]),
      ),
      http.post("*/secretstore/secrets/:tenantId/:keyName/grant/accept", () =>
        HttpResponse.json({ error: wayBack, conflict: "tagKeyUnavailable" }, { status: 409 }),
      ),
    );

    renderWithProviders(<SecretsPage />, { initialRoute: "/manage/secrets" });
    await userEvent.click(await screen.findByTestId("confirm-grant-changed-key"));

    await waitFor(() => expect(toastMock.error).toHaveBeenCalledWith(expect.stringContaining(wayBack)));
    expect(toastMock.success).not.toHaveBeenCalled();
  });
});
