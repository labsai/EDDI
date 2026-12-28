import { describe, it, expect, beforeEach } from "vitest";
import { http, HttpResponse } from "msw";
import { server } from "@eddi/app-kit/test/mocks/server";
import { isPreMarkerOperator } from "../operator-discovery";
import { OPERATOR_MARKER_SINCE_REVISION } from "../operator-marker";
import { buildToolApprovals } from "@/lib/operator/tool-scopes";

/**
 * Recognising an operator set up by EDDI 6.5 or earlier, which never got the
 * descriptor marker. The answer lets an upgrade retire the agent and hand its
 * vault grants on, so every condition is checked to be load-bearing.
 */
const ID = "op-65";
const SELF = "http://127.0.0.1:7070";

interface Served {
  name?: string;
  gate?: boolean;
  target?: string;
  /** The version the store reports as current; version 1 of the tools targets this instance. */
  currentVersion?: number;
}

function serve({ name = "EDDI Platform Operator", gate = true, target = SELF, currentVersion = 1 }: Served = {}) {
  server.use(
    http.get("*/administration/operator/self-url", () => HttpResponse.json({ baseUrl: SELF, source: "loopback" })),
    http.get(`*/agentstore/agents/${ID}/currentversion`, () => HttpResponse.json(currentVersion)),
    http.get(`*/descriptorstore/descriptors/${ID}`, () =>
      HttpResponse.json({ resource: `eddi://ai.labs.agent/agentstore/agents/${ID}?version=1`, name, description: "" }),
    ),
    http.get(`*/agentstore/agents/${ID}`, ({ request }) => {
      const version = new URL(request.url).searchParams.get("version");
      return HttpResponse.json({
        ...(gate ? { hitlConfig: { toolApprovals: buildToolApprovals() } } : {}),
        workflows: [`eddi://ai.labs.workflow/workflowstore/workflows/wf?version=${version}`],
      });
    }),
    http.get("*/workflowstore/workflows/wf", ({ request }) => {
      const version = new URL(request.url).searchParams.get("version");
      return HttpResponse.json({
        workflowSteps: [
          {
            type: "eddi://ai.labs.httpcalls",
            config: { uri: `eddi://ai.labs.httpcalls/apicallstore/apicalls/calls?version=${version}` },
          },
        ],
      });
    }),
    http.get("*/apicallstore/apicalls/calls", ({ request }) =>
      HttpResponse.json({
        // Version 1 always targets this instance; only the current version may count.
        targetServerUrl: new URL(request.url).searchParams.get("version") === "1" && currentVersion !== 1 ? SELF : target,
        httpCalls: [],
      }),
    ),
  );
}

describe("isPreMarkerOperator", () => {
  beforeEach(() => server.resetHandlers());

  it.each([
    ["6.5.0, which recorded revision 2", 2],
    ["6.4, which recorded none", undefined],
  ])("recognises an operator from %s", async (_name, provisionedRevision) => {
    serve();
    await expect(isPreMarkerOperator({ agentId: ID, provisionedRevision })).resolves.toBe(true);
  });

  it("refuses an operator recorded at a revision that stamps the marker", async () => {
    serve();
    await expect(
      isPreMarkerOperator({ agentId: ID, provisionedRevision: OPERATOR_MARKER_SINCE_REVISION }),
    ).resolves.toBe(false);
  });

  it.each([
    ["is not named as an operator", { name: "Billing bot" }],
    ["has no verified approval gate", { gate: false }],
    ["has tools aimed at another server", { target: "http://elsewhere.example:7070" }],
    ["aims elsewhere in its current version only", { target: "http://elsewhere.example:7070", currentVersion: 2 }],
  ] as [string, Served][])("refuses an agent that %s", async (_name, served) => {
    serve(served);
    await expect(isPreMarkerOperator({ agentId: ID, provisionedRevision: 2 })).resolves.toBe(false);
  });

  it("does not let the config's own base URL vouch for the agent it names", async () => {
    serve({ target: "http://elsewhere.example:7070" });
    const config = { agentId: ID, provisionedRevision: 2, apiBaseUrl: "http://elsewhere.example:7070" };
    await expect(isPreMarkerOperator(config)).resolves.toBe(false);
  });
});
