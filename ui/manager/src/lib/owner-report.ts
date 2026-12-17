/**
 * The Agent Health owner report page's data: the token from the URL fragment and
 * the one unauthenticated read of `GET /health/reports/{token}`.
 *
 * A report link is `<base>/manage/health-report#<token>`. The token is in the
 * fragment because a browser never sends a fragment to any server: the page's
 * own request, the identity provider (the page is routed outside the sign-in
 * anyway) and every referrer see `/manage/health-report` and nothing more. The
 * read below does put the token in a path, `/health/reports/<token>`, which is
 * the endpoint's contract; EDDI scrubs it from its traces, and a proxy's access
 * log is the deployment's to mask (docs/agent-health.md, "Owner report links").
 *
 * Why a bare `fetch` and not `ApiClient`: the reader has no account. `ApiClient`
 * attaches this browser's Keycloak bearer when there is one (an admin opening a
 * link they made) and refreshes on a 401, and neither belongs on a public read
 * that a token alone authorizes. So: no credentials, no referrer, never cached.
 */

/** A token's shape: 43 base64url characters (32 bytes, no padding). */
const TOKEN = /^[A-Za-z0-9_-]{43}$/;

/** The token in a location's fragment (`#<token>`), or `null` when there is none or it is malformed. */
export function tokenFromHash(hash: string): string | null {
  const raw = hash.startsWith("#") ? hash.slice(1) : hash;
  return TOKEN.test(raw) ? raw : null;
}

export interface OwnerReportInterval {
  low: number;
  high: number;
}

export interface OwnerReportMeasure {
  id: string;
  label: string;
  kind: string;
  critical: boolean;
  unit: string | null;
  value: number | null;
  n: number;
  interval: OwnerReportInterval | null;
  baseline: number | null;
  delta: number | null;
  significant: boolean;
  band: string | null;
}

export interface OwnerReportSection {
  restricted: boolean;
  coverage?: number | null;
  measures: OwnerReportMeasure[];
}

export interface OwnerReportReason {
  measureId: string | null;
  severity: string;
  text: string;
}

export interface OwnerReportCheck {
  id: string;
  label: string;
  state: string;
  at: string | null;
  stale: boolean;
}

export interface OwnerReportBrand {
  productName: string | null;
  tagline: string | null;
  poweredBy: boolean;
  logoUrl: string | null;
  primaryColor: string | null;
}

/** `GET /health/reports/{token}` — `HealthReports.SharedHealthReport` on the server. */
export interface OwnerReport {
  agentName: string | null;
  period: { from: string; to: string; days: number } | null;
  status: string | null;
  reasons: OwnerReportReason[];
  generatedAt: string | null;
  dataThrough: string | null;
  sections: Record<string, OwnerReportSection>;
  checks: OwnerReportCheck[];
  expiresAt: string | null;
  brand: OwnerReportBrand | null;
}

export type OwnerReportResult =
  | { kind: "ok"; report: OwnerReport }
  /** Unknown, expired or revoked — the server does not say which, on purpose. */
  | { kind: "not-found" }
  /** 429 or 503: the link is fine, the server asks to try again later. */
  | { kind: "busy" }
  | { kind: "error" };

/** The order the server lists sections in (`HealthDefaults.SECTIONS`). */
export const OWNER_REPORT_SECTIONS = ["reliability", "effectiveness", "quality", "efficiency", "adoption", "business"] as const;

/**
 * Reads the report once. Never with credentials (no cookie, no `Authorization`),
 * never with a referrer, never from or into a cache.
 */
export async function fetchOwnerReport(token: string, signal?: AbortSignal): Promise<OwnerReportResult> {
  let res: Response;
  try {
    res = await fetch(new URL(`/health/reports/${encodeURIComponent(token)}`, window.location.origin), {
      method: "GET",
      credentials: "omit",
      referrerPolicy: "no-referrer",
      cache: "no-store",
      headers: { Accept: "application/json" },
      signal,
    });
  } catch (e) {
    if (signal?.aborted) throw e;
    return { kind: "error" };
  }
  if (res.status === 404) return { kind: "not-found" };
  if (res.status === 429 || res.status === 503) return { kind: "busy" };
  if (!res.ok) return { kind: "error" };
  try {
    return { kind: "ok", report: (await res.json()) as OwnerReport };
  } catch {
    return { kind: "error" };
  }
}

/** A measure's value for display, in the reader's locale. */
export function formatMeasureValue(value: number | null, unit: string | null, locale: string): string {
  if (value === null || value === undefined || Number.isNaN(value)) return "—";
  switch (unit) {
    case "ratio":
      return new Intl.NumberFormat(locale, { style: "percent", maximumFractionDigits: 1 }).format(value);
    case "usd":
      return new Intl.NumberFormat(locale, { style: "currency", currency: "USD", maximumFractionDigits: 4 }).format(value);
    case "ms":
      return `${new Intl.NumberFormat(locale, { maximumFractionDigits: 0 }).format(value)} ms`;
    default:
      return new Intl.NumberFormat(locale, { maximumFractionDigits: 2 }).format(value);
  }
}
