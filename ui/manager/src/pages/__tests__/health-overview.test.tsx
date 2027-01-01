import { describe, expect, it } from "vitest";
import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { http, HttpResponse } from "msw";
import { renderWithProviders } from "@eddi/app-kit/test/test-utils";
import { server } from "@eddi/app-kit/test/mocks/server";
import { portfolioFixture } from "@eddi/app-kit/test/mocks/health-fixtures";
import { healthPortfolioHandler } from "@eddi/app-kit/test/mocks/health-handlers";
import { HealthOverviewPage } from "../health-overview";

describe("HealthOverviewPage", () => {
  it("lists agents needs-me-first with their status, reason and key measures (H4)", async () => {
    server.use(healthPortfolioHandler("H4"));
    renderWithProviders(<HealthOverviewPage />);
    const rows = await screen.findAllByTestId("health-overview-row");
    // The backend sorts by attention; the page keeps its order.
    expect(rows[0]).toHaveAttribute("data-agent-id", "health-attention");
    expect(within(rows[0]!).getByTestId("health-status-badge")).toHaveAttribute("data-status", "NEEDS_ATTENTION");
    expect(within(rows[0]!).getByTestId("health-row-reason")).toHaveTextContent("Resolution 41%");
    expect(within(rows[0]!).getAllByTestId("health-row-measure")).toHaveLength(3);
    expect(within(rows[0]!).getByRole("link")).toHaveAttribute("href", "/manage/agentview/health-attention#health");
  });

  it("follows the cursor: Load more appends the next page and goes away at the end", async () => {
    renderWithProviders(<HealthOverviewPage />);
    expect(await screen.findAllByTestId("health-overview-row")).toHaveLength(3);
    await userEvent.click(screen.getByTestId("health-overview-more"));
    await waitFor(() => expect(screen.getAllByTestId("health-overview-row")).toHaveLength(6));
    expect(screen.queryByTestId("health-overview-more")).toBeNull();
  });

  it("shows the platform-incident banner once, and flags the affected agent", async () => {
    renderWithProviders(<HealthOverviewPage />);
    const banner = await screen.findByTestId("health-platform-incident");
    expect(banner).toHaveTextContent("RATE_LIMITED");
    const rows = await screen.findAllByTestId("health-overview-row");
    expect(within(rows[0]!).getByTestId("health-row-incident")).toBeInTheDocument();
    expect(within(rows[1]!).queryByTestId("health-row-incident")).toBeNull();
    await userEvent.click(screen.getByTestId("health-overview-more"));
    await waitFor(() => expect(screen.getAllByTestId("health-overview-row")).toHaveLength(6));
    expect(screen.getAllByTestId("health-platform-incident")).toHaveLength(1);
  });

  it("says so when the backend has no status yet: by default (H3) no row has a status or a reason", async () => {
    renderWithProviders(<HealthOverviewPage />);
    await userEvent.click(await screen.findByTestId("health-overview-more"));
    await waitFor(() => expect(screen.getAllByTestId("health-overview-row")).toHaveLength(6));
    for (const row of screen.getAllByTestId("health-overview-row")) {
      expect(within(row).queryByTestId("health-status-badge")).toBeNull();
      expect(within(row).getByTestId("health-row-no-status")).toBeInTheDocument();
      expect(within(row).queryByTestId("health-row-reason")).toBeNull();
    }
  });

  it("shows no rows of the previous period while the new one loads", async () => {
    let release: () => void = () => {};
    const gate = new Promise<void>((r) => (release = r));
    server.use(
      http.get("*/health/agents", async ({ request }) => {
        if (new URL(request.url).searchParams.get("period") !== "30d") return;
        await gate;
      }),
    );
    try {
      renderWithProviders(<HealthOverviewPage />);
      expect(await screen.findAllByTestId("health-overview-row")).toHaveLength(3);
      await userEvent.click(screen.getByTestId("health-overview-period-30d"));
      await waitFor(() => expect(screen.queryAllByTestId("health-overview-row")).toHaveLength(0));
      release();
      expect(await screen.findAllByTestId("health-overview-row")).toHaveLength(3);
    } finally {
      release();
    }
  });

  it("filters by status (H4)", async () => {
    server.use(healthPortfolioHandler("H4"));
    renderWithProviders(<HealthOverviewPage />);
    await screen.findAllByTestId("health-overview-row");
    await userEvent.click(screen.getByTestId("health-status-filter-WATCH"));
    await waitFor(() => expect(screen.getAllByTestId("health-overview-row")).toHaveLength(1));
    expect(screen.getAllByTestId("health-overview-row")[0]).toHaveAttribute("data-agent-id", "health-silence");
    expect(screen.getByTestId("health-status-filter-WATCH")).toHaveAttribute("aria-pressed", "true");
  });

  it("shows an uncounted session total as a dash with the reason, never as zero", async () => {
    renderWithProviders(<HealthOverviewPage />);
    await userEvent.click(await screen.findByTestId("health-overview-more"));
    await waitFor(() => expect(screen.getAllByTestId("health-overview-row")).toHaveLength(6));
    const row = screen.getAllByTestId("health-overview-row").find((r) => r.getAttribute("data-agent-id") === "health-evaluating")!;
    expect(within(row).getByTestId("health-row-sessions-unknown")).toHaveTextContent("—");
    expect(within(row).getByTestId("health-row-sessions")).not.toHaveTextContent("0");
    expect(within(row).getByTestId("health-row-hint")).toHaveTextContent("turn-row retention");
    // The key measure without a value says why, too.
    expect(within(row).getByTestId("health-row-measure-hint")).toBeInTheDocument();
    expect(within(row).getByTestId("health-row-measure")).toHaveTextContent("—");
  });

  it("reads incident days as days, whatever the time zone", async () => {
    renderWithProviders(<HealthOverviewPage />);
    const banner = await screen.findByTestId("health-platform-incident");
    // 2026-11-08 is a UTC day; shown in a zone behind UTC it would read as the 7th.
    expect(banner).toHaveTextContent(/\b8\b/);
    expect(banner).not.toHaveTextContent(/\b7\b/);
  });

  it("replaces the status tiles with a notice, not four zeros, while statuses are not calculated", async () => {
    // The backend before H4: every status is null, so any status filter returns no items.
    server.use(
      http.get("*/health/agents", ({ request }) => {
        const filtered = new URL(request.url).searchParams.has("status");
        const items = filtered ? [] : portfolioFixture().items.map((i) => ({ ...i, status: null }));
        return HttpResponse.json({ items, platformIncidents: [], nextCursor: null, agentsTruncated: false });
      }),
    );
    renderWithProviders(<HealthOverviewPage />);
    expect(await screen.findAllByTestId("health-overview-row")).not.toHaveLength(0);
    // Review finding: the tiles showed four zeros here, reading as "nothing wrong". They give way to the notice.
    expect(await screen.findByTestId("health-status-uncalculated")).toBeInTheDocument();
    expect(screen.queryByTestId("health-status-tiles")).toBeNull();
    expect(screen.queryByTestId("health-overview-empty-status")).toBeNull();
  });

  it("says only that no agents match when statuses are calculated and none has the chosen one", async () => {
    server.use(
      http.get("*/health/agents", ({ request }) => {
        const filtered = new URL(request.url).searchParams.has("status");
        return HttpResponse.json({ items: filtered ? [] : portfolioFixture("H4").items, platformIncidents: [], nextCursor: null, agentsTruncated: false });
      }),
    );
    renderWithProviders(<HealthOverviewPage />);
    expect(await screen.findAllByTestId("health-overview-row")).not.toHaveLength(0);
    await userEvent.click(screen.getByTestId("health-status-filter-WATCH"));
    expect(await screen.findByTestId("health-overview-empty")).toBeInTheDocument();
    expect(screen.queryByTestId("health-overview-empty-status")).toBeNull();
  });

  it("names an agent saved without a name instead of rendering an empty link", async () => {
    server.use(
      http.get("*/health/agents", () => {
        const items = portfolioFixture().items.map((i, n) => (n === 0 ? { ...i, agentName: null } : n === 1 ? { ...i, agentName: "" } : i));
        return HttpResponse.json({ items, platformIncidents: [], nextCursor: null, agentsTruncated: false });
      }),
    );
    renderWithProviders(<HealthOverviewPage />);
    const rows = await screen.findAllByTestId("health-overview-row");
    expect(within(rows[0]!).getByRole("link")).toHaveTextContent("Unnamed Agent");
    expect(within(rows[1]!).getByRole("link")).toHaveTextContent("Unnamed Agent");
  });

  it("says when the backend looked at only part of the agents", async () => {
    server.use(
      http.get("*/health/agents", () => HttpResponse.json({ items: portfolioFixture().items, platformIncidents: [], nextCursor: null, agentsTruncated: true })),
    );
    renderWithProviders(<HealthOverviewPage />);
    await screen.findAllByTestId("health-overview-row");
    expect(screen.getByTestId("health-overview-truncated")).toBeInTheDocument();
  });

  it("does not say so when every agent was looked at", async () => {
    renderWithProviders(<HealthOverviewPage />);
    await screen.findAllByTestId("health-overview-row");
    expect(screen.queryByTestId("health-overview-truncated")).toBeNull();
  });

  it("lists an agent repeated by the next page once", async () => {
    server.use(
      http.get("*/health/agents", ({ request }) => {
        const items = portfolioFixture().items;
        const cursor = new URL(request.url).searchParams.get("cursor");
        // The order moved between the pages: the second page starts with the first page's last agent.
        return cursor
          ? HttpResponse.json({ items: [items[items.length - 1]!, { ...items[0]!, agentId: "health-extra" }], platformIncidents: [], nextCursor: null, agentsTruncated: false })
          : HttpResponse.json({ items, platformIncidents: [], nextCursor: String(items.length), agentsTruncated: false });
      }),
    );
    renderWithProviders(<HealthOverviewPage />);
    const first = await screen.findAllByTestId("health-overview-row");
    await userEvent.click(screen.getByTestId("health-overview-more"));
    await waitFor(() => expect(screen.getAllByTestId("health-overview-row")).toHaveLength(first.length + 1));
    const ids = screen.getAllByTestId("health-overview-row").map((r) => r.getAttribute("data-agent-id"));
    expect(new Set(ids).size).toBe(ids.length);
  });

  it("counts an agent repeated by the next page once in the status tiles", async () => {
    server.use(
      http.get("*/health/agents", ({ request }) => {
        const items = portfolioFixture("H4").items;
        const cursor = new URL(request.url).searchParams.get("cursor");
        return cursor
          ? HttpResponse.json({ items: [items[items.length - 1]!], platformIncidents: [], nextCursor: null, agentsTruncated: false })
          : HttpResponse.json({ items, platformIncidents: [], nextCursor: String(items.length), agentsTruncated: false });
      }),
    );
    renderWithProviders(<HealthOverviewPage />);
    const first = await screen.findAllByTestId("health-overview-row");
    await userEvent.click(screen.getByTestId("health-overview-more"));
    await waitFor(() => expect(screen.queryByTestId("health-overview-more")).toBeNull());
    const total = (["HEALTHY", "WATCH", "NEEDS_ATTENTION", "NOT_ENOUGH_DATA"] as const)
      .map((s) => Number(screen.getByTestId(`health-status-count-${s}`).textContent))
      .reduce((a, b) => a + b, 0);
    // The repeated agent is on both pages but counted once: the tiles add up to the rated agents of the first page.
    expect(total).toBe(portfolioFixture("H4").items.filter((i) => i.status !== null).length);
    expect(first.length).toBeGreaterThan(0);
  });

  it("counts agents per status in the tiles, which double as the status filter (H4)", async () => {
    server.use(healthPortfolioHandler("H4"));
    renderWithProviders(<HealthOverviewPage />);
    await screen.findAllByTestId("health-overview-row");
    // The first page holds three agents and more pages follow: the counts are a lower bound.
    const attention = screen.getByTestId("health-status-count-NEEDS_ATTENTION");
    await waitFor(() => expect(attention.textContent).toMatch(/^\d+\+$/));
    const tile = screen.getByTestId("health-status-filter-NEEDS_ATTENTION");
    expect(tile).toHaveAttribute("aria-pressed", "false");
    await userEvent.click(tile);
    expect(tile).toHaveAttribute("aria-pressed", "true");
  });

  it("shows an error with a retry, not an empty list, and unknown counts when the portfolio cannot be loaded", async () => {
    server.use(http.get("*/health/agents", () => HttpResponse.json({ message: "boom" }, { status: 500 })));
    renderWithProviders(<HealthOverviewPage />);
    expect(await screen.findByTestId("error-state-retry")).toBeInTheDocument();
    expect(screen.queryByTestId("health-overview-empty")).toBeNull();
    expect(screen.getByTestId("health-status-count-HEALTHY")).toHaveTextContent("—");
  });
});
