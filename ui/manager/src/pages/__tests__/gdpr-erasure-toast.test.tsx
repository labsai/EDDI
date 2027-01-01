import { beforeEach, describe, expect, it, vi } from "vitest";
import { screen, waitFor } from "@testing-library/react";
import { http, HttpResponse } from "msw";
import { renderWithProviders, userEvent } from "@eddi/app-kit/test/test-utils";
import { GdprPage } from "@/pages/gdpr";
import { server } from "@eddi/app-kit/test/mocks/server";

/** A partial erasure (207) used to toast "User data deleted successfully". */

const toastMock = vi.hoisted(() => ({
  success: vi.fn(),
  error: vi.fn(),
  info: vi.fn(),
  warning: vi.fn(),
}));
vi.mock("sonner", () => ({ toast: toastMock }));

beforeEach(() => {
  for (const fn of Object.values(toastMock)) fn.mockClear();
});

async function erase() {
  renderWithProviders(<GdprPage />, { initialRoute: "/manage/gdpr" });
  const user = userEvent.setup();
  await user.type(screen.getByTestId("gdpr-user-id"), "user-123");
  await user.click(screen.getByTestId("gdpr-delete-btn"));
  await user.type(await screen.findByTestId("gdpr-confirm-input"), "user-123");
  await user.click(await screen.findByRole("button", { name: /yes, delete all data/i }));
  await screen.findByTestId("gdpr-results");
}

describe("GDPR erasure toast", () => {
  it("warns instead of reporting success for a partial erasure", async () => {
    server.use(
      http.delete("*/admin/gdpr/:userId", ({ params }) =>
        HttpResponse.json(
          { userId: params.userId, failedSteps: ["attachments"], complete: false },
          { status: 207 },
        ),
      ),
    );
    await erase();
    await waitFor(() => expect(toastMock.warning).toHaveBeenCalledTimes(1));
    expect(toastMock.warning.mock.calls[0]![0]).toMatch(/incomplete/i);
    expect(toastMock.success).not.toHaveBeenCalled();
  });

  it.each([
    ["with counters", { memoriesDeleted: 1 }],
    ["with every counter at zero", { memoriesDeleted: 0 }],
  ])("says that kept documents still need review, %s", async (_, counters) => {
    server.use(
      http.delete("*/admin/gdpr/:userId", ({ params }) =>
        HttpResponse.json({
          userId: params.userId,
          ...counters,
          failedSteps: [],
          reviewItems: ["team:engineering/handbook (document kept; contributor pseudonymized)"],
          complete: true,
        }),
      ),
    );
    await erase();
    await waitFor(() => expect(toastMock.warning).toHaveBeenCalledTimes(1));
    expect(toastMock.warning.mock.calls[0]![0]).toMatch(/review/i);
    expect(toastMock.success).not.toHaveBeenCalled();
    expect(toastMock.info).not.toHaveBeenCalled();
    expect(screen.getByTestId("gdpr-review-items")).toHaveTextContent("team:engineering/handbook");
    expect(screen.queryByTestId("gdpr-no-data")).not.toBeInTheDocument();
  });

  it("names data that is still stored, and reports neither completion nor 'nothing found'", async () => {
    server.use(
      http.delete("*/admin/gdpr/:userId", ({ params }) =>
        HttpResponse.json(
          {
            userId: params.userId,
            memoriesDeleted: 0,
            failedSteps: [],
            outstanding: ["personalKnowledgeBases: the vectors of knowledge base kb-1 are still in its vector store"],
          },
          { status: 200 },
        ),
      ),
    );
    await erase();
    await waitFor(() => expect(toastMock.warning).toHaveBeenCalledTimes(1));
    expect(toastMock.warning.mock.calls[0]![0]).toMatch(/incomplete/i);
    expect(toastMock.success).not.toHaveBeenCalled();
    expect(screen.getByTestId("gdpr-outstanding")).toHaveTextContent("knowledge base kb-1");
    // No step failed, so none is asked for again.
    expect(screen.queryByTestId("gdpr-failed-steps")).not.toBeInTheDocument();
    expect(screen.queryByTestId("gdpr-no-data")).not.toBeInTheDocument();
  });

  it("counts deleted team documents as something found", async () => {
    server.use(
      http.delete("*/admin/gdpr/:userId", ({ params }) =>
        HttpResponse.json({
          userId: params.userId,
          memoriesDeleted: 0,
          failedSteps: [],
          additionalDeleted: { teamDocumentsDeleted: 2 },
          complete: true,
        }),
      ),
    );
    await erase();
    await waitFor(() => expect(toastMock.success).toHaveBeenCalledTimes(1));
    expect(toastMock.info).not.toHaveBeenCalled();
    expect(screen.queryByTestId("gdpr-no-data")).not.toBeInTheDocument();
    expect(screen.getByTestId("gdpr-team-documents-deleted")).toHaveTextContent("2");
  });

  it("still reports a complete erasure as a success", async () => {
    await erase();
    await waitFor(() => expect(toastMock.success).toHaveBeenCalledTimes(1));
    expect(toastMock.warning).not.toHaveBeenCalled();
    // a server without team libraries does not report the counter
    expect(screen.queryByTestId("gdpr-team-documents-deleted")).not.toBeInTheDocument();
  });
});
