import { type APIRequestContext, expect, test } from "@playwright/test";
import { API_BASE, type Fixture, tokenFor, waitForBackend } from "./auth-helpers";

/**
 * MCP tool role gates, over `/mcp`, with OIDC enforced.
 *
 * The MCP tools carry no `@RolesAllowed`: every `@Tool` method opens with
 * `McpToolUtils.requireAnyRole(identity, authEnabled, McpToolTiers.of(name))`,
 * which reads the injected `SecurityIdentity`. `McpRoleTierParityTest` measures
 * that gate for every tool and every role, but it calls the methods directly with
 * a mocked identity. What it cannot show is the part quarkus-mcp-server owns:
 * that when the library invokes a tool for an HTTP request, the identity the tool
 * sees is the caller's, and a refusal reaches the client as a refusal. A library
 * upgrade (2.x -> 3.x) is exactly when that could change, so it is asserted here,
 * end to end, with real Keycloak tokens.
 *
 * Every refusal has a control with the same token: `initialize` succeeds (so the
 * token was accepted and this is not a 401 at the door), a tool the role IS
 * admitted to runs, and the administrator runs the very tool that was refused.
 */

type Outcome = "refused" | "admitted";

/**
 * Read-only tools from the classes whose role checks were in question, with the
 * outcome each fixture must get. The tiers are McpToolTiers / McpRoles:
 * HITL = admin, editor, user, approver; OVERSIGHT = admin, editor, approver;
 * AUTHOR = admin, editor; ADMIN_ONLY = admin; DOCS = every EDDI role.
 * The fixtures' roles are USERS in auth-helpers.ts.
 */
const MATRIX: Record<string, Record<Fixture, Outcome>> = {
  // McpDocTools, DOCS: the control every fixture passes.
  list_docs: { admin: "admitted", user: "admitted", viewer: "admitted" },
  // McpVersionTools, ADMIN_ONLY.
  get_eddi_version: { admin: "admitted", user: "refused", viewer: "refused" },
  // McpHitlTools, HITL: eddi-user is admitted, eddi-viewer is not (L5).
  list_pending_approvals: { admin: "admitted", user: "admitted", viewer: "refused" },
  // McpOversightTools, OVERSIGHT.
  count_pending_audit_samples: { admin: "admitted", user: "refused", viewer: "refused" },
  // McpAlertTools, AUTHOR.
  list_alert_events: { admin: "admitted", user: "refused", viewer: "refused" },
  // McpPricingTools, AUTHOR.
  read_model_prices: { admin: "admitted", user: "refused", viewer: "refused" },
  // McpConversationTools, AUTHOR.
  list_agents: { admin: "admitted", user: "refused", viewer: "refused" },
};

/** Tools whose admitted call must also succeed outright, not merely pass the gate. */
const MUST_SUCCEED = new Set(["list_docs", "get_eddi_version"]);

/** The text requireAnyRole puts into its ForbiddenException. */
const ROLE_REFUSAL = /requires one of roles/;

/** JSON or one SSE frame, depending on what the server chose to answer with. */
function jsonRpc(body: string): Record<string, unknown> {
  const data = body.startsWith("event:") || body.startsWith("data:")
    ? body.split("\n").filter((l) => l.startsWith("data:")).map((l) => l.slice(5).trim()).join("")
    : body;
  return JSON.parse(data) as Record<string, unknown>;
}

const MCP_HEADERS = {
  Accept: "application/json, text/event-stream",
  "Content-Type": "application/json",
};

async function openSession(request: APIRequestContext, token: string): Promise<Record<string, string>> {
  const headers: Record<string, string> = { ...MCP_HEADERS, Authorization: `Bearer ${token}` };
  const initialize = await request.post(`${API_BASE}/mcp`, {
    headers,
    data: {
      jsonrpc: "2.0",
      id: 1,
      method: "initialize",
      params: {
        protocolVersion: "2025-06-18",
        capabilities: {},
        clientInfo: { name: "eddi-auth-e2e-roles", version: "1.0.0" },
      },
    },
  });
  expect(
    initialize.status(),
    `/mcp refused the token at the door, so no role check below would mean anything: ${await initialize.text()}`,
  ).toBe(200);
  const session = initialize.headers()["mcp-session-id"];
  if (session) headers["Mcp-Session-Id"] = session;
  await request.post(`${API_BASE}/mcp`, {
    headers,
    data: { jsonrpc: "2.0", method: "notifications/initialized" },
  });
  return headers;
}

type ToolResult = { isError?: boolean; content?: { type?: string; text?: string }[] };

async function callTool(
  request: APIRequestContext,
  headers: Record<string, string>,
  name: string,
  id: number,
): Promise<ToolResult> {
  const res = await request.post(`${API_BASE}/mcp`, {
    headers,
    data: { jsonrpc: "2.0", id, method: "tools/call", params: { name, arguments: {} } },
  });
  const text = await res.text();
  expect(res.status(), `tools/call ${name} answered ${res.status()}: ${text}`).toBe(200);
  const body = jsonRpc(text);
  // A role refusal is a tool error (McpErrorResultInterceptor), never a JSON-RPC
  // error: an unknown tool or a protocol failure would show up here instead.
  expect(body.error, `tools/call ${name} failed at the protocol level: ${text}`).toBeUndefined();
  expect(body.result, `tools/call ${name} returned no result: ${text}`).toBeTruthy();
  return body.result as ToolResult;
}

function resultText(result: ToolResult): string {
  return (result.content ?? []).map((c) => c.text ?? "").join("\n");
}

test.describe("MCP tool role gates hold over /mcp with real tokens", () => {
  test.beforeAll(async ({ request }) => {
    await waitForBackend(request);
  });

  for (const fixture of ["viewer", "user", "admin"] as const) {
    test(`${fixture}: each tool admits or refuses exactly as its tier says`, async ({ request }) => {
      const token = await tokenFor(request, fixture);
      const headers = await openSession(request, token);

      let id = 10;
      for (const [tool, outcomes] of Object.entries(MATRIX)) {
        const result = await callTool(request, headers, tool, id++);
        const text = resultText(result);

        if (outcomes[fixture] === "refused") {
          expect(result.isError, `${fixture} ran ${tool}, which its roles do not admit: ${text}`).toBe(true);
          expect(text, `${fixture} got an error from ${tool}, but not the role refusal`).toMatch(ROLE_REFUSAL);
          expect(text).toContain("\"errorCode\":\"FORBIDDEN\"");
        } else {
          expect(
            text,
            `${fixture} was role-refused by ${tool}, which its roles admit — the identity did not reach the tool`,
          ).not.toMatch(ROLE_REFUSAL);
          if (MUST_SUCCEED.has(tool)) {
            expect(result.isError, `${fixture}: ${tool} failed: ${text}`).not.toBe(true);
          }
        }
      }
    });
  }
});
