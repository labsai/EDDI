import { afterAll, afterEach, beforeAll, describe, expect, it } from "vitest";
import { fireEvent, screen, waitFor } from "@testing-library/react";
import { http, HttpResponse } from "msw";
import { setupServer } from "msw/node";
import { renderWithProviders } from "@eddi/app-kit/test/test-utils";
import { handlers } from "@eddi/app-kit/test/mocks/handlers";
import { GroupAdvancedEditor } from "@eddi/app-kit/components/groups/group-advanced-editor";
import type { AgentGroupConfiguration } from "@eddi/app-kit/lib/api/groups";

/**
 * `negotiationConfig` bounds the concession ledger. The block is a default, not
 * a switch: without it the backend uses 5 / 50 / 20, and it cuts a number above
 * its ceiling (20 / 500 / 100) without saying so, so the form refuses one.
 */
const server = setupServer(...handlers);
beforeAll(() => server.listen({ onUnhandledRequest: "bypass" }));
afterEach(() => server.resetHandlers());
afterAll(() => server.close());

function makeConfig(over: Partial<AgentGroupConfiguration>): AgentGroupConfiguration {
  return {
    name: "G", description: "", style: "NEGOTIATION", maxRounds: 1, members: [], moderatorAgentId: null, phases: null,
    protocol: { agentTimeoutSeconds: 180, onAgentFailure: "SKIP", maxRetries: 2, onMemberUnavailable: "SKIP" },
    ...over,
  } as AgentGroupConfiguration;
}

function renderAndCapture(config: AgentGroupConfiguration) {
  const seen: { body?: AgentGroupConfiguration } = {};
  server.use(
    http.put("*/groupstore/groups/:id", async ({ request }) => {
      seen.body = (await request.json()) as AgentGroupConfiguration;
      return new HttpResponse(null, { status: 200, headers: { Location: "eddi://ai.labs.group/groupstore/groups/grp1?version=2" } });
    }),
  );
  renderWithProviders(<GroupAdvancedEditor config={config} groupId="grp1" groupVersion={1} onDone={() => {}} />);
  return seen;
}
const save = () => fireEvent.click(screen.getByTestId("adv-save"));
const type = (key: string, value: string) =>
  fireEvent.change(screen.getByTestId(`adv-negotiation-${key}`), { target: { value } });

describe("Negotiation limits in the collaboration settings", () => {
  it("names the limits that apply without a block, and stores none", async () => {
    const seen = renderAndCapture(makeConfig({}));
    expect(screen.getByTestId("adv-negotiation-hint")).toHaveTextContent(
      "5 concessions per turn, 50 in total, and the newest 20 shown",
    );
    save();
    await waitFor(() => expect(seen.body).toBeDefined());
    expect("negotiationConfig" in seen.body!).toBe(false);
  });

  it("stores only the limits that were typed", async () => {
    const seen = renderAndCapture(makeConfig({}));
    fireEvent.click(screen.getByTestId("adv-negotiation-enable"));
    type("maxConcessionsPerMove", "3");
    save();
    await waitFor(() => expect(seen.body).toBeDefined());
    expect(seen.body!.negotiationConfig).toEqual({ maxConcessionsPerMove: 3 });
  });

  it("refuses a number the backend would cut, and names the ceiling", async () => {
    renderAndCapture(makeConfig({}));
    fireEvent.click(screen.getByTestId("adv-negotiation-enable"));
    type("maxLedgerConcessions", "501");
    expect(screen.getByTestId("adv-negotiation-maxLedgerConcessions-error")).toHaveTextContent("500");
    expect(screen.getByTestId("adv-save")).toBeDisabled();
    type("maxLedgerConcessions", "500");
    expect(screen.getByTestId("adv-save")).toBeEnabled();
  });

  it("unticking removes the block", async () => {
    const seen = renderAndCapture(makeConfig({ negotiationConfig: { maxConcessionsPerMove: 3 } }));
    fireEvent.click(screen.getByTestId("adv-negotiation-enable"));
    save();
    await waitFor(() => expect(seen.body).toBeDefined());
    expect("negotiationConfig" in seen.body!).toBe(false);
  });

  it("is absent for a team that never negotiates, unless a block is stored", () => {
    renderAndCapture(makeConfig({ style: "ROUND_TABLE" }));
    expect(screen.queryByTestId("adv-negotiation")).not.toBeInTheDocument();
  });
});
