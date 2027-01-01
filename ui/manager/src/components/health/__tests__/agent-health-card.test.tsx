import { afterEach, beforeEach, describe, expect, it } from "vitest";
import { screen, waitFor, within } from "@testing-library/react";
import { http, HttpResponse } from "msw";
import { renderWithProviders } from "@eddi/app-kit/test/test-utils";
import { server } from "@eddi/app-kit/test/mocks/server";
import { AuthContext, GUEST_CONTEXT, type AuthContextValue } from "@eddi/app-kit/components/auth/auth-context";
import type { HealthStatus, Portfolio, PortfolioItem } from "@eddi/app-kit/lib/api/health";
import { AgentHealthCard } from "../agent-health-card";

function as(roles: string[]): AuthContextValue {
  return { ...GUEST_CONTEXT, method: "keycloak", roles, user: null };
}

/** A portfolio row as the backend sends it (IRestHealthPortfolio), with only what the card reads varied. */
function row(agentId: string, status: HealthStatus | null, reason?: string): PortfolioItem {
  return {
    agentId,
    agentName: `Agent ${agentId}`,
    status,
    preset: "support",
    topReason: reason ? { measureId: "agentFailureRate", severity: "RED", text: reason, markerId: null } : null,
    sessions: 12,
    sessionsDelta: null,
    hint: null,
    keyMeasures: [],
    platformIncident: false,
  };
}

function portfolio(items: PortfolioItem[], more: Partial<Portfolio> = {}): Portfolio {
  return { items, platformIncidents: [], nextCursor: null, agentsTruncated: false, ...more };
}

let requests: string[];
const record = ({ request }: { request: Request }) => {
  const url = new URL(request.url);
  if (url.pathname.startsWith("/health") || url.pathname.startsWith("/alerts")) requests.push(`${url.pathname}${url.search}`);
};
beforeEach(() => {
  requests = [];
  server.events.on("request:start", record);
});
afterEach(() => {
  server.events.removeListener("request:start", record);
});

function serve(p: Portfolio | number, alerts: { total: number } | number = { total: 0 }) {
  server.use(
    http.get("*/health/agents", () => (typeof p === "number" ? HttpResponse.json({ message: "boom" }, { status: p }) : HttpResponse.json(p))),
    http.get("*/alerts/events", () =>
      typeof alerts === "number" ? new HttpResponse(null, { status: alerts }) : HttpResponse.json({ total: alerts.total, index: 0, limit: 1, events: [] }),
    ),
  );
}

const renderCard = (auth: AuthContextValue = as(["eddi-admin"])) =>
  renderWithProviders(
    <AuthContext.Provider value={auth}>
      <AgentHealthCard />
    </AuthContext.Provider>,
    { initialRoute: "/manage" },
  );

describe("AgentHealthCard (dashboard)", () => {
  it("counts agents per status and lists the ones that need a look, most urgent first, linked to their Health panel", async () => {
    serve(
      portfolio([
        row("a1", "WATCH", "Response time drifting"),
        row("a2", "NEEDS_ATTENTION", "Agent-caused failures 67 % (target ≤ 1 %)"),
        row("a3", "HEALTHY"),
        row("a4", "NOT_ENOUGH_DATA"),
        row("a5", "NOT_ENOUGH_DATA"),
      ]),
      { total: 3 },
    );
    renderCard();
    const counts = await screen.findByTestId("dashboard-health-counts");
    expect(within(counts).getByTestId("dashboard-health-count-NEEDS_ATTENTION")).toHaveTextContent("1");
    expect(within(counts).getByTestId("dashboard-health-count-WATCH")).toHaveTextContent("1");
    expect(within(counts).getByTestId("dashboard-health-count-HEALTHY")).toHaveTextContent("1");
    expect(within(counts).getByTestId("dashboard-health-count-NOT_ENOUGH_DATA")).toHaveTextContent("2");

    const list = screen.getByTestId("dashboard-health-attention");
    const links = within(list).getAllByRole("link");
    expect(links.map((l) => l.getAttribute("data-testid"))).toEqual(["dashboard-health-agent-a2", "dashboard-health-agent-a1"]);
    expect(links[0]).toHaveAttribute("href", "/manage/agentview/a2#health");
    expect(links[0]).toHaveTextContent("Agent-caused failures 67 %");

    const alerts = await screen.findByTestId("dashboard-health-alerts");
    expect(alerts).toHaveTextContent("3");
    expect(alerts).toHaveAttribute("href", "/manage/alerts?source=HEALTH");
    // The inbox's own filter: unacknowledged HEALTH events only.
    expect(requests.some((r) => r.startsWith("/alerts/events") && r.includes("source=HEALTH") && r.includes("acknowledged=false"))).toBe(true);
  });

  it("asks for the overview's first page, so the overview opens from the same cache entry", async () => {
    serve(portfolio([row("a1", "HEALTHY")]));
    renderCard();
    await screen.findByTestId("dashboard-health-counts");
    expect(requests.filter((r) => r.startsWith("/health/agents"))).toEqual(["/health/agents?period=7d&sort=attention"]);
  });

  it("marks the counts as a lower bound while the portfolio has more pages", async () => {
    serve(portfolio([row("a1", "HEALTHY"), row("a2", "HEALTHY")], { nextCursor: "100" }));
    renderCard();
    expect(await screen.findByTestId("dashboard-health-count-HEALTHY")).toHaveTextContent("2+");
  });

  it("says all is clear when no agent needs attention, and shows no alert line without open alerts", async () => {
    serve(portfolio([row("a1", "HEALTHY"), row("a2", "NOT_ENOUGH_DATA")]), { total: 0 });
    renderCard();
    await screen.findByTestId("dashboard-health-all-clear");
    expect(screen.queryByTestId("dashboard-health-attention")).toBeNull();
    await waitFor(() => expect(requests.some((r) => r.startsWith("/alerts/events"))).toBe(true));
    expect(screen.queryByTestId("dashboard-health-alerts")).toBeNull();
  });

  it("does not declare all clear when the portfolio is capped: an agent that was not assessed may need attention", async () => {
    server.use(
      http.get("*/health/agents", () => HttpResponse.json(portfolio([row("a1", "HEALTHY")], { agentsTruncated: true }))),
      http.get("*/alerts/events", () => HttpResponse.json({ total: 0, index: 0, limit: 1, events: [] })),
    );
    renderCard();
    const partial = await screen.findByTestId("dashboard-health-all-clear-partial");
    expect(partial).toHaveTextContent(/not assessed/i);
    expect(screen.queryByTestId("dashboard-health-all-clear")).toBeNull();
  });

  it("does not call agents without a status 'all clear' on a backend that calculates none", async () => {
    serve(portfolio([row("a1", null), row("a2", null)]));
    renderCard();
    await screen.findByTestId("dashboard-health-unrated");
    expect(screen.queryByTestId("dashboard-health-all-clear")).toBeNull();
    // Nor show four tiles of 0, which read as "nothing wrong" too.
    expect(screen.queryByTestId("dashboard-health-counts")).toBeNull();
  });

  it("has an empty state when there are no agents", async () => {
    serve(portfolio([]));
    renderCard();
    await screen.findByTestId("dashboard-health-empty");
    expect(screen.queryByTestId("dashboard-health-counts")).toBeNull();
  });

  it("shows a loading state, then the content", async () => {
    let release: () => void = () => {};
    const gate = new Promise<void>((r) => (release = r));
    server.use(
      http.get("*/health/agents", async () => {
        await gate;
        return HttpResponse.json(portfolio([row("a1", "HEALTHY")]));
      }),
    );
    renderCard();
    expect(await screen.findByTestId("dashboard-health-loading")).toBeInTheDocument();
    release();
    await screen.findByTestId("dashboard-health-counts");
    expect(screen.queryByTestId("dashboard-health-loading")).toBeNull();
  });

  it("shows an error with a retry, not an empty portfolio, when the portfolio cannot be loaded", async () => {
    serve(500);
    renderCard();
    const error = await screen.findByTestId("dashboard-health-error");
    expect(within(error).getByTestId("error-state-retry")).toBeInTheDocument();
    expect(screen.queryByTestId("dashboard-health-empty")).toBeNull();
    expect(screen.queryByTestId("dashboard-health-all-clear")).toBeNull();
  });

  /**
   * The inbox as the backend answers a non-administrator (RestAlertEvents → AlertAccess.requireScope): no
   * agentId is 400 AGENT_ID_REQUIRED; with one, that agent's events. `byAgent` holds the open totals.
   */
  function serveScopedAlerts(byAgent: Record<string, number>) {
    server.use(
      http.get("*/alerts/events", ({ request }) => {
        const agentId = new URL(request.url).searchParams.get("agentId");
        if (!agentId) return HttpResponse.json({ error: "AGENT_ID_REQUIRED", message: "agentId is required" }, { status: 400 });
        return HttpResponse.json({ total: byAgent[agentId] ?? 0, index: 0, limit: 1, events: [] });
      }),
    );
  }

  // Review finding: the card asked an editor's inbox for every agent's alerts, which the backend refuses
  // with 400 for a non-administrator, so every editor dashboard load failed one request and never showed the line.
  it("asks an editor's alerts per listed agent, never unscoped, and links the inbox to the one agent with alerts", async () => {
    server.use(
      http.get("*/health/agents", () =>
        HttpResponse.json(portfolio([row("a1", "NEEDS_ATTENTION", "Bad"), row("a2", "WATCH", "Drifting"), row("a3", "HEALTHY")])),
      ),
    );
    serveScopedAlerts({ a1: 2, a2: 0 });
    renderCard(as(["eddi-editor"]));
    const line = await screen.findByTestId("dashboard-health-alerts");
    expect(line).toHaveTextContent("2");
    expect(line).toHaveAttribute("href", "/manage/alerts?source=HEALTH&agentId=a1");
    const alertCalls = requests.filter((r) => r.startsWith("/alerts/events"));
    expect(alertCalls.every((r) => r.includes("agentId="))).toBe(true);
    expect(alertCalls.map((r) => new URLSearchParams(r.split("?")[1]).get("agentId")).sort()).toEqual(["a1", "a2"]);
  });

  it("marks an editor's alert total as incomplete when one agent's query fails, instead of counting it as zero", async () => {
    server.use(
      http.get("*/health/agents", () =>
        HttpResponse.json(portfolio([row("a1", "NEEDS_ATTENTION", "Bad"), row("a2", "WATCH", "Drifting")])),
      ),
      http.get("*/alerts/events", ({ request }) => {
        const agentId = new URL(request.url).searchParams.get("agentId");
        if (agentId === "a2") return HttpResponse.json({ message: "boom" }, { status: 500 });
        return HttpResponse.json({ total: 2, index: 0, limit: 1, events: [] });
      }),
    );
    renderCard(as(["eddi-editor"]));
    expect(await screen.findByTestId("dashboard-health-alerts")).toHaveTextContent("2");
    expect(await screen.findByTestId("dashboard-health-alerts-incomplete")).toBeInTheDocument();
  });

  it("shows an editor no alert total until every listed agent's query has settled", async () => {
    let release: () => void = () => {};
    const gate = new Promise<void>((r) => (release = r));
    server.use(
      http.get("*/health/agents", () =>
        HttpResponse.json(portfolio([row("a1", "NEEDS_ATTENTION", "Bad"), row("a2", "WATCH", "Drifting")])),
      ),
      http.get("*/alerts/events", async ({ request }) => {
        const agentId = new URL(request.url).searchParams.get("agentId");
        if (agentId === "a2") await gate;
        return HttpResponse.json({ total: agentId === "a1" ? 2 : 1, index: 0, limit: 1, events: [] });
      }),
    );
    renderCard(as(["eddi-editor"]));
    await screen.findByTestId("dashboard-health-attention");
    await waitFor(() => expect(requests.filter((r) => r.startsWith("/alerts/events"))).toHaveLength(2));
    // Let a1's answer arrive and render while a2's is still held.
    await new Promise((r) => setTimeout(r, 100));
    expect(screen.queryByTestId("dashboard-health-alerts")).toBeNull();
    release();
    const line = await screen.findByTestId("dashboard-health-alerts");
    expect(line).toHaveTextContent("3");
    expect(line).toHaveAttribute("href", "/manage/alerts?source=HEALTH");
  });

  it("sends an editor no alert request when no agent needs a look", async () => {
    serve(portfolio([row("a1", "HEALTHY")]));
    serveScopedAlerts({});
    renderCard(as(["eddi-editor"]));
    await screen.findByTestId("dashboard-health-all-clear");
    await new Promise((r) => setTimeout(r, 100));
    expect(requests.filter((r) => r.startsWith("/alerts/events"))).toEqual([]);
  });

  it("renders nothing and requests nothing for a role that may not open the health overview", async () => {
    serve(portfolio([row("a1", "NEEDS_ATTENTION", "Bad")]), { total: 2 });
    renderCard(as(["eddi-viewer"]));
    // Give a wrongly-enabled query every chance to fire.
    await new Promise((r) => setTimeout(r, 150));
    expect(screen.queryByTestId("dashboard-health-card")).toBeNull();
    expect(requests).toEqual([]);
  });
});
