import { describe, it, expect, vi } from "vitest";
import { screen, waitFor } from "@testing-library/react";
import { http, HttpResponse } from "msw";
import { renderWithProviders, userEvent } from "@eddi/app-kit/test/test-utils";
import { server } from "@eddi/app-kit/test/mocks/server";
import { CreateResourceDialog } from "../create-resource-dialog";

function captureCreate(): unknown[] {
  const received: unknown[] = [];
  server.use(
    http.post("*/ragstore/rags", async ({ request }) => {
      received.push(await request.json());
      return new HttpResponse(null, {
        status: 201,
        headers: { Location: "eddi://ai.labs.rag/ragstore/rags/6a1f0c2e9b7d4e5f8a3c1d2b?version=1" },
      });
    }),
  );
  return received;
}

describe("creating a knowledge base", () => {
  it.each([
    [false, {}],
    [true, { audience: "OWNER" }],
  ])("asks for owner-only answers: %s", async (ownerOnly, body) => {
    const user = userEvent.setup();
    const received = captureCreate();
    renderWithProviders(<CreateResourceDialog open onClose={vi.fn()} typeSlug="rag" typeName="Knowledge Base" />);

    if (ownerOnly) await user.click(screen.getByTestId("resource-owner-only"));
    await user.click(screen.getByTestId("create-resource-submit"));

    await waitFor(() => expect(received).toEqual([body]));
  });

  it("offers it for no other resource type", () => {
    renderWithProviders(<CreateResourceDialog open onClose={vi.fn()} typeSlug="output" typeName="Output" />);
    expect(screen.queryByTestId("resource-owner-only")).not.toBeInTheDocument();
  });
});
