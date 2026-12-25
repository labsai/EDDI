import { describe, expect, it } from "vitest";
import { screen, waitFor } from "@testing-library/react";
import { renderWithProviders, userEvent } from "@eddi/app-kit/test/test-utils";
import { SecretsPage } from "@/pages/secrets";
import { server } from "@eddi/app-kit/test/mocks/server";
import { http, HttpResponse } from "msw";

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
  it("says so on the row, and one click confirms it", async () => {
    let unverified = true;
    const confirmed: string[] = [];
    server.use(
      http.get("*/secretstore/secrets/default", () =>
        HttpResponse.json([
          secret("changed-key", unverified ? { grantUnverified: true } : {}),
          secret("fine-key"),
        ]),
      ),
      http.post("*/secretstore/secrets/:tenantId/:keyName/grant/accept", ({ params }) => {
        confirmed.push(`${params.tenantId}/${params.keyName}`);
        unverified = false;
        return HttpResponse.json({ accepted: true });
      }),
    );

    renderWithProviders(<SecretsPage />, { initialRoute: "/manage/secrets" });

    expect(await screen.findByTestId("grant-unverified-changed-key")).toBeInTheDocument();
    expect(screen.queryByTestId("grant-unverified-fine-key")).not.toBeInTheDocument();

    await userEvent.click(screen.getByTestId("confirm-grant-changed-key"));

    await waitFor(() => expect(confirmed).toEqual(["default/changed-key"]));
    // The list is read again, and the notice is gone with the mark.
    await waitFor(() =>
      expect(screen.queryByTestId("grant-unverified-changed-key")).not.toBeInTheDocument(),
    );
  });
});
