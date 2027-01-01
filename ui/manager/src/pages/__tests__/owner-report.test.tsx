import { afterEach, beforeEach, describe, expect, it } from "vitest";
import { render, screen, waitFor, act } from "@testing-library/react";
import { http, HttpResponse } from "msw";
import { server } from "@eddi/app-kit/test/mocks/server";
import { api } from "@eddi/app-kit/lib/api-client";
import { userEvent } from "@eddi/app-kit/test/test-utils";
import { OwnerReportPage } from "@/pages/owner-report";
import { fetchOwnerReport, formatMeasureValue, tokenFromHash, type OwnerReport } from "@/lib/owner-report";

/**
 * The Agent Health owner report page and its one read. The fixture is the
 * server's `HealthReports.SharedHealthReport` shape as `RestSharedHealthReport`
 * writes it (every null written, sections only the link's).
 */

const TOKEN = "Ab3_-".padEnd(43, "x");

const REPORT: OwnerReport & Record<string, unknown> = {
  agentName: "Support Bot",
  period: { from: "2026-11-03", to: "2026-12-02", days: 30 },
  baseline: { from: "2026-10-04", to: "2026-11-02" },
  status: "WATCH",
  reasons: [{ measureId: "fallbackRate", severity: "AMBER", text: "Fallback answers 7.4 % (was 3.1 %)", markerId: null } as never],
  preset: "support",
  generatedAt: "2026-12-03T08:00:00Z",
  dataThrough: "2026-12-02",
  sections: {
    reliability: {
      restricted: false,
      measures: [
        {
          id: "fallbackRate", label: "Fallback answers", kind: "SCORED", critical: false, unit: "ratio", value: 0.074, n: 812,
          interval: { low: 0.06, high: 0.09 }, baseline: 0.031, delta: 0.043, significant: true, band: "AMBER",
        },
      ],
    },
    adoption: {
      restricted: false,
      measures: [
        {
          id: "sessions", label: "Sessions", kind: "INFORMATIONAL", critical: false, unit: "count", value: 1200, n: 1200,
          interval: null, baseline: null, delta: null, significant: false, band: null,
        },
      ],
    },
  },
  checks: [{ id: "goldenSuite", label: "Golden conversations", state: "PASS", at: "2026-12-01T10:00:00Z", stale: false }],
  expiresAt: "2027-01-02T08:00:00Z",
  brand: { productName: "Acme Assist", tagline: null, poweredBy: true, logoUrl: "/branding/logo", primaryColor: null },
};

interface Seen {
  url: string;
  authorization: string | null;
  cookie: string | null;
  credentials: string;
}

/** Answers `GET /health/reports/:token` with `respond`, recording every request. */
function serveReport(respond: () => Response) {
  const seen: Seen[] = [];
  server.use(
    http.get("*/health/reports/:token", ({ request }) => {
      seen.push({
        url: request.url,
        authorization: request.headers.get("authorization"),
        cookie: request.headers.get("cookie"),
        credentials: request.credentials,
      });
      return respond();
    }),
  );
  return seen;
}

function openAt(hash: string) {
  window.history.replaceState({}, "", `/manage/health-report${hash}`);
}

describe("tokenFromHash", () => {
  it("takes 43 base64url characters after the #, and nothing else", () => {
    expect(tokenFromHash(`#${TOKEN}`)).toBe(TOKEN);
    expect(tokenFromHash(TOKEN)).toBe(TOKEN);
    expect(tokenFromHash("")).toBeNull();
    expect(tokenFromHash("#")).toBeNull();
    expect(tokenFromHash(`#${TOKEN}x`)).toBeNull();
    expect(tokenFromHash(`#${TOKEN.slice(1)}`)).toBeNull();
    expect(tokenFromHash(`#${TOKEN.slice(1)}=`)).toBeNull();
    expect(tokenFromHash(`#${TOKEN.slice(0, 42)}/`)).toBeNull();
  });
});

describe("formatMeasureValue", () => {
  it("formats by unit", () => {
    expect(formatMeasureValue(0.074, "ratio", "en")).toBe("7.4%");
    expect(formatMeasureValue(1234.4, "ms", "en")).toBe("1,234 ms");
    expect(formatMeasureValue(null, "ratio", "en")).toBe("—");
  });
});

describe("fetchOwnerReport", () => {
  afterEach(() => api.clearAuthToken());

  it("reads the report without this browser's bearer, cookies or a referrer, even when the Manager holds a token", async () => {
    // An admin opening a link they made has a Keycloak session in this tab.
    api.setAuthToken("admin-session-token");
    const seen = serveReport(() => HttpResponse.json(REPORT));

    const result = await fetchOwnerReport(TOKEN);

    expect(result).toEqual({ kind: "ok", report: REPORT });
    expect(seen).toHaveLength(1);
    expect(new URL(seen[0]!.url).pathname).toBe(`/health/reports/${TOKEN}`);
    expect(seen[0]!.authorization).toBeNull();
    expect(seen[0]!.cookie).toBeNull();
    expect(seen[0]!.credentials).toBe("omit");
  });

  it.each([
    [404, "not-found"],
    [429, "busy"],
    [503, "busy"],
    [500, "error"],
  ] as const)("maps %i to %s", async (status, kind) => {
    serveReport(() => HttpResponse.json({ error: "x" }, { status }));
    expect(await fetchOwnerReport(TOKEN)).toEqual({ kind });
  });
});

describe("OwnerReportPage", () => {
  beforeEach(() => {
    document.head.querySelectorAll("meta[data-owner-report]").forEach((m) => m.remove());
  });
  afterEach(() => openAt(""));

  it("renders the report from the token in the fragment, read once", async () => {
    const seen = serveReport(() => HttpResponse.json(REPORT));
    openAt(`#${TOKEN}`);

    render(<OwnerReportPage />);

    expect(await screen.findByTestId("owner-report-agent")).toHaveTextContent("Support Bot");
    expect(screen.getByTestId("owner-report-status")).toHaveAttribute("data-status", "WATCH");
    expect(screen.getByTestId("owner-report-reasons")).toHaveTextContent("Fallback answers 7.4 % (was 3.1 %)");
    expect(screen.getByTestId("owner-report-measure-fallbackRate")).toHaveTextContent("7.4%");
    expect(screen.getByTestId("owner-report-section-adoption")).toBeInTheDocument();
    expect(screen.queryByTestId("owner-report-section-effectiveness")).toBeNull();
    expect(screen.getByTestId("owner-report-check-goldenSuite")).toBeInTheDocument();
    expect(screen.queryByTestId("owner-report-check-stale-goldenSuite")).toBeNull();
    expect(screen.getByTestId("owner-report-expires")).toBeInTheDocument();
    expect(screen.getByRole("img")).toHaveAttribute("src", "/branding/logo");
    // The unbranded EDDI wordmark is a white glyph: shown as a plain image it vanished on the light page.
    // It is the sidebar's wordmark now, dark in light mode and white in dark mode.
    expect(screen.getByTestId("owner-report-logo")).toHaveClass("invert", "dark:invert-0");
    // One read: no polling, no second fetch from a re-render.
    await new Promise((r) => setTimeout(r, 50));
    expect(seen).toHaveLength(1);
  });

  it("shows a dash, never an empty heading, for an agent saved without a name", async () => {
    // A new agent's descriptor name is "" (ResourceUtilities.createDocumentDescriptor), not null.
    serveReport(() => HttpResponse.json({ ...REPORT, agentName: "" }));
    openAt(`#${TOKEN}`);
    render(<OwnerReportPage />);
    expect(await screen.findByTestId("owner-report-agent")).toHaveTextContent("—");
  });

  it("sets a no-referrer meta tag while mounted", async () => {
    serveReport(() => HttpResponse.json(REPORT));
    openAt(`#${TOKEN}`);
    const { unmount } = render(<OwnerReportPage />);
    await screen.findByTestId("owner-report-agent");
    expect(document.head.querySelector('meta[name="referrer"]')?.getAttribute("content")).toBe("no-referrer");
    unmount();
    expect(document.head.querySelector("meta[data-owner-report]")).toBeNull();
  });

  it("says the link is incomplete, without any request, when the fragment holds no token", async () => {
    const seen = serveReport(() => HttpResponse.json(REPORT));
    openAt("");
    render(<OwnerReportPage />);
    expect(screen.getByTestId("owner-report-no-token")).toBeInTheDocument();
    await new Promise((r) => setTimeout(r, 50));
    expect(seen).toHaveLength(0);
  });

  it("says an unknown, expired or revoked link is not available", async () => {
    serveReport(() => HttpResponse.json({ error: "not_found" }, { status: 404 }));
    openAt(`#${TOKEN}`);
    render(<OwnerReportPage />);
    expect(await screen.findByTestId("owner-report-not-found")).toBeInTheDocument();
    expect(screen.queryByTestId("owner-report-retry")).toBeNull();
  });

  it("offers Try again after a 429, and reads again only when asked", async () => {
    let calls = 0;
    const seen = serveReport(() =>
      ++calls === 1 ? HttpResponse.json({ error: "too_many_requests" }, { status: 429 }) : HttpResponse.json(REPORT),
    );
    openAt(`#${TOKEN}`);
    render(<OwnerReportPage />);

    await userEvent.click(await screen.findByTestId("owner-report-retry"));

    expect(await screen.findByTestId("owner-report-agent")).toHaveTextContent("Support Bot");
    expect(seen).toHaveLength(2);
  });

  it("reads the new token when only the fragment changes", async () => {
    const other = "Z".repeat(43);
    const seen = serveReport(() => HttpResponse.json(REPORT));
    openAt("");
    render(<OwnerReportPage />);
    expect(screen.getByTestId("owner-report-no-token")).toBeInTheDocument();

    act(() => {
      openAt(`#${other}`);
      window.dispatchEvent(new HashChangeEvent("hashchange"));
    });

    await waitFor(() => expect(screen.getByTestId("owner-report-agent")).toBeInTheDocument());
    expect(new URL(seen[0]!.url).pathname).toBe(`/health/reports/${other}`);
  });
});
