import { describe, it, expect, vi } from "vitest";
import { screen, waitFor } from "@testing-library/react";
import { renderWithProviders, userEvent } from "@eddi/app-kit/test/test-utils";
import { OrphansPage } from "@/pages/orphans";
import { server } from "@eddi/app-kit/test/mocks/server";
import { http, HttpResponse } from "msw";
import { toast } from "sonner";

vi.mock("sonner", async (orig) => {
  const actual = await orig<typeof import("sonner")>();
  return { ...actual, toast: { ...actual.toast, error: vi.fn(), success: vi.fn() } };
});

// Mock the onboarding store so maybeAutoStart is a no-op
vi.mock("@/hooks/use-onboarding", () => ({
  useOnboarding: () => vi.fn(),
}));

function renderOrphans() {
  return renderWithProviders(<OrphansPage />);
}

describe("OrphansPage", () => {
  it("renders the page container", () => {
    renderOrphans();
    expect(screen.getByTestId("orphans-page")).toBeInTheDocument();
  });

  it("renders the title and description", () => {
    renderOrphans();
    expect(screen.getByText("Unused resources")).toBeInTheDocument();
    expect(
      screen.getByText(
        "Find and clean up resources not referenced by any agent or workflow."
      )
    ).toBeInTheDocument();
  });

  it("shows pre-scan empty state with scan buttons", () => {
    renderOrphans();
    expect(screen.getByTestId("pre-scan-state")).toBeInTheDocument();
    expect(screen.getByTestId("pre-scan-button")).toBeInTheDocument();
    expect(screen.getByTestId("scan-button")).toBeInTheDocument();
  });

  it("shows include-deleted checkbox", () => {
    renderOrphans();
    expect(screen.getByTestId("include-deleted-checkbox")).toBeInTheDocument();
  });

  it("toggles include-deleted checkbox", async () => {
    renderOrphans();
    const user = userEvent.setup();
    const checkbox = screen.getByTestId(
      "include-deleted-checkbox"
    ) as HTMLInputElement;
    expect(checkbox.checked).toBe(false);
    await user.click(checkbox);
    expect(checkbox.checked).toBe(true);
  });

  it("triggers scan and shows results grouped by type", async () => {
    renderOrphans();
    const user = userEvent.setup();

    await user.click(screen.getByTestId("scan-button"));

    await waitFor(() => {
      expect(screen.getByText("5 unused resources found")).toBeInTheDocument();
    });

    // Should show orphan names from mock data
    expect(
      screen.getByText("Legacy Support Workflow (v1)")
    ).toBeInTheDocument();
    expect(
      screen.getByText("Deprecated Greeting Rules")
    ).toBeInTheDocument();
    expect(
      screen.getByText("Archived French Responses")
    ).toBeInTheDocument();
    expect(
      screen.getByText("Old GPT-3.5 Config")
    ).toBeInTheDocument();
  });

  it("shows version badges for orphans with versions", async () => {
    renderOrphans();
    const user = userEvent.setup();

    await user.click(screen.getByTestId("scan-button"));

    await waitFor(() => {
      // Orphan3 has version=2
      expect(screen.getByText("v2")).toBeInTheDocument();
    });
  });

  it("shows deleted badges on soft-deleted orphans", async () => {
    renderOrphans();
    const user = userEvent.setup();

    await user.click(screen.getByTestId("scan-button"));

    await waitFor(() => {
      // Two orphans are marked deleted in mock
      const deletedBadges = screen.getAllByText("Deleted");
      expect(deletedBadges.length).toBe(2);
    });
  });

  it("shows purge button and confirmation dialog", async () => {
    renderOrphans();
    const user = userEvent.setup();

    await user.click(screen.getByTestId("scan-button"));

    await waitFor(() => {
      expect(screen.getByTestId("purge-button")).toBeInTheDocument();
    });

    await user.click(screen.getByTestId("purge-button"));

    // Confirmation should state the true (all-orphans) scope, not just "Are you sure?"
    expect(
      screen.getByText(/Permanently delete all 5 unused resources/),
    ).toBeInTheDocument();
    expect(screen.getByTestId("alert-dialog-confirm")).toBeInTheDocument();
    expect(screen.getByText("Cancel")).toBeInTheDocument();
  });

  it("requires typing the orphan count before the purge can be confirmed", async () => {
    renderOrphans();
    const user = userEvent.setup();
    await user.click(screen.getByTestId("scan-button"));
    await waitFor(() => expect(screen.getByTestId("purge-button")).toBeInTheDocument());
    await user.click(screen.getByTestId("purge-button"));

    const confirm = screen.getByTestId("alert-dialog-confirm");
    expect(confirm).toBeDisabled();
    await user.type(screen.getByTestId("orphans-purge-confirm-input"), "4");
    expect(confirm).toBeDisabled();
    await user.clear(screen.getByTestId("orphans-purge-confirm-input"));
    await user.type(screen.getByTestId("orphans-purge-confirm-input"), "5");
    expect(confirm).toBeEnabled();
  });

  it("shows the server's reason when a purge is refused", async () => {
    server.use(
      http.delete("*/administration/orphans", () =>
        HttpResponse.json({ error: "incomplete_scan: reverse lookup failed" }, { status: 409 }),
      ),
    );
    renderOrphans();
    const user = userEvent.setup();
    await user.click(screen.getByTestId("scan-button"));
    await waitFor(() => expect(screen.getByTestId("purge-button")).toBeInTheDocument());
    await user.click(screen.getByTestId("purge-button"));
    await user.type(screen.getByTestId("orphans-purge-confirm-input"), "5");
    await user.click(screen.getByTestId("alert-dialog-confirm"));

    // The title explains the refusal in the user's language; the server's
    // reason is kept as the detail.
    await waitFor(() =>
      expect(toast.error).toHaveBeenCalledWith(
        expect.any(String),
        expect.objectContaining({
          description: expect.stringContaining("incomplete_scan: reverse lookup failed"),
        }),
      ),
    );
  });

  it("links each orphan to its detail page so it can be inspected before purging", async () => {
    renderOrphans();
    const user = userEvent.setup();
    await user.click(screen.getByTestId("scan-button"));
    await waitFor(() => expect(screen.getByText("Deprecated Greeting Rules")).toBeInTheDocument());

    expect(screen.getByText("Deprecated Greeting Rules").closest("a")).toHaveAttribute(
      "href",
      "/manage/resources/rules/orphan2",
    );
    expect(screen.getByText("Legacy Support Workflow (v1)").closest("a")).toHaveAttribute(
      "href",
      "/manage/workflowview/orphan1",
    );
  });

  it("withdraws Purge All when a rescan fails, so a stale report cannot be purged", async () => {
    renderOrphans();
    const user = userEvent.setup();
    await user.click(screen.getByTestId("scan-button"));
    await waitFor(() => expect(screen.getByTestId("purge-button")).toBeInTheDocument());

    server.use(
      http.get("*/administration/orphans", () =>
        HttpResponse.json({ message: "down" }, { status: 503 }),
      ),
    );
    await user.click(screen.getByTestId("scan-button"));

    await waitFor(() => expect(screen.getByTestId("refetch-error-notice")).toBeInTheDocument());
    expect(screen.queryByTestId("purge-button")).not.toBeInTheDocument();
  });

  it("shows an error, not the empty 'scan your platform' state, when the scan fails", async () => {
    server.use(
      http.get("*/administration/orphans", () =>
        HttpResponse.json({ message: "Reference scan unavailable" }, { status: 503 }),
      ),
    );
    renderOrphans();
    const user = userEvent.setup();
    await user.click(screen.getByTestId("scan-button"));

    await waitFor(() => expect(screen.getByTestId("error-state")).toBeInTheDocument());
    expect(screen.getByTestId("orphans-scan-error")).toHaveTextContent("Reference scan unavailable");
    expect(screen.queryByTestId("pre-scan-state")).not.toBeInTheDocument();
  });

  // Regression: DELETE /administration/orphans has no selection parameter — it
  // purges every orphan, re-checking each one is unreferenced right before the
  // delete. The page offered per-row checkboxes and a "Delete N selected"
  // button that opened the purge-ALL confirmation. A selection the server
  // cannot honour is not offered at all now.
  it("offers no per-row selection, only the purge the server actually performs", async () => {
    renderOrphans();
    const user = userEvent.setup();
    await user.click(screen.getByTestId("scan-button"));
    await waitFor(() => expect(screen.getByTestId("purge-button")).toBeInTheDocument());

    expect(screen.queryAllByRole("checkbox").filter((c) => c.getAttribute("data-testid") !== "include-deleted-checkbox")).toHaveLength(0);
    expect(screen.queryByTestId("delete-selected-btn")).not.toBeInTheDocument();
    expect(screen.queryByTestId("select-all-btn")).not.toBeInTheDocument();
  });

  it("shows when the scan ran, not when the page last re-rendered", async () => {
    vi.useFakeTimers({ toFake: ["Date"] });
    try {
      vi.setSystemTime(new Date("2026-09-26T08:00:00"));
      renderOrphans();
      const user = userEvent.setup();
      await user.click(screen.getByTestId("scan-button"));
      const label = await screen.findByTestId("orphans-last-scanned");
      const scannedAt = label.textContent;

      // An hour later something re-renders the page (opening the confirm).
      vi.setSystemTime(new Date("2026-09-26T09:00:00"));
      await user.click(screen.getByTestId("purge-button"));

      expect(screen.getByTestId("orphans-last-scanned").textContent).toBe(scannedAt);
    } finally {
      vi.useRealTimers();
    }
  });

  it("cancel button in purge confirmation hides it", async () => {
    renderOrphans();
    const user = userEvent.setup();

    await user.click(screen.getByTestId("scan-button"));

    await waitFor(() => {
      expect(screen.getByTestId("purge-button")).toBeInTheDocument();
    });

    await user.click(screen.getByTestId("purge-button"));
    expect(
      screen.getByText(/Permanently delete all 5 unused resources/),
    ).toBeInTheDocument();

    await user.click(screen.getByText("Cancel"));
    expect(
      screen.queryByText(/Permanently delete all 5 unused resources/),
    ).not.toBeInTheDocument();
  });

  it("pre-scan button triggers scan too", async () => {
    renderOrphans();
    const user = userEvent.setup();

    await user.click(screen.getByTestId("pre-scan-button"));

    await waitFor(() => {
      expect(screen.getByText("5 unused resources found")).toBeInTheDocument();
    });
  });

  it("shows empty results after scan when no orphans", async () => {
    server.use(
      http.get("*/administration/orphans", () => {
        return HttpResponse.json({
          totalOrphans: 0,
          deletedCount: 0,
          orphans: [],
        });
      })
    );

    renderOrphans();
    const user = userEvent.setup();

    await user.click(screen.getByTestId("scan-button"));

    await waitFor(() => {
      expect(screen.getByText("No unused resources found")).toBeInTheDocument();
    });

    // No select all or purge button when 0 orphans
    expect(screen.queryByTestId("select-all-btn")).not.toBeInTheDocument();
    expect(screen.queryByTestId("purge-button")).not.toBeInTheDocument();
  });
});

/**
 * An incomplete reference scan makes MORE resources look unreferenced, never
 * fewer, so the list it produces is a set of false positives rather than a
 * shorter true one. EDDI refuses to purge on one — 409 `incomplete_scan` — so
 * the page's job is to say why before the operator reaches for the button.
 */
describe("OrphansPage — incomplete scan", () => {
  /** Serve one scan result and run a scan. */
  async function scanReturning(body: Record<string, unknown>) {
    server.use(
      http.get("*/administration/orphans", () => HttpResponse.json(body)),
    );
    renderOrphans();
    const user = userEvent.setup();
    await user.click(screen.getByTestId("scan-button"));
  }

  const partial = {
    totalOrphans: 2,
    deletedCount: 0,
    scanComplete: false,
    scanWarning: "reverse lookup failed for eddi://ai.labs.workflow",
    orphans: [
      {
        resourceUri: "eddi://ai.labs.output/outputstore/outputsets/o1?version=1",
        type: "eddi://ai.labs.output",
        name: "Maybe orphaned",
        deleted: false,
      },
    ],
  };

  it("warns and names the cause when the scan did not finish", async () => {
    await scanReturning(partial);

    await waitFor(() => {
      expect(screen.getByTestId("orphans-scan-incomplete")).toBeInTheDocument();
    });
    expect(screen.getByTestId("orphans-scan-warning")).toHaveTextContent(
      "reverse lookup failed",
    );
  });

  it("withholds the purge control while the scan is incomplete", async () => {
    // The list still renders — it is worth reading, just not worth acting on.
    await scanReturning(partial);

    await waitFor(() => {
      expect(screen.getByTestId("orphans-scan-incomplete")).toBeInTheDocument();
    });
    expect(screen.queryByTestId("purge-button")).not.toBeInTheDocument();
  });

  it("says nothing and offers the purge when the scan finished", async () => {
    // The other direction: a warning shown unconditionally would satisfy the
    // tests above while blocking every ordinary purge.
    await scanReturning({ ...partial, scanComplete: true, scanWarning: null });

    await waitFor(() => {
      expect(screen.getByTestId("purge-button")).toBeInTheDocument();
    });
    expect(screen.queryByTestId("orphans-scan-incomplete")).not.toBeInTheDocument();
  });

  it("treats a report with no flag at all as complete", async () => {
    // An EDDI predating the field. Reading absence as incomplete would block
    // purging on every existing deployment.
    await scanReturning({
      totalOrphans: partial.totalOrphans,
      deletedCount: partial.deletedCount,
      orphans: partial.orphans,
    });

    await waitFor(() => {
      expect(screen.getByTestId("purge-button")).toBeInTheDocument();
    });
    expect(screen.queryByTestId("orphans-scan-incomplete")).not.toBeInTheDocument();
  });
});
