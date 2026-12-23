import { describe, it, expect } from "vitest";
import { server } from "@eddi/app-kit/test/mocks/server";
import { http, HttpResponse } from "msw";
import { createGroup, updateGroup, type AgentGroupConfiguration } from "@eddi/app-kit/lib/api/groups";

/**
 * The backend compares a member's role untrimmed, but strips the name after
 * `ROLE:`, so a padded role can never be addressed. Both writes trim it.
 */
describe("group writes trim member roles", () => {
  const config = {
    name: "g",
    members: [
      { agentId: "a", displayName: "A", speakingOrder: 1, role: "  Lead Reviewer " },
      { agentId: "b", displayName: "B", speakingOrder: 2, role: "   " },
      { agentId: "c", displayName: "C", speakingOrder: 3, role: null },
    ],
  } as unknown as AgentGroupConfiguration;

  const roles = (body: unknown) => (body as AgentGroupConfiguration).members.map((m) => m.role);

  it("on create", async () => {
    let body: unknown;
    server.use(
      http.post("*/groupstore/groups", async ({ request }) => {
        body = await request.json();
        return new HttpResponse(null, { status: 201 });
      }),
    );
    await createGroup(config);
    expect(roles(body)).toEqual(["Lead Reviewer", null, null]);
  });

  it("on update", async () => {
    let body: unknown;
    server.use(
      http.put("*/groupstore/groups/:id", async ({ request }) => {
        body = await request.json();
        return new HttpResponse(null, { status: 200 });
      }),
    );
    await updateGroup("g1", 1, config);
    expect(roles(body)).toEqual(["Lead Reviewer", null, null]);
  });
});
