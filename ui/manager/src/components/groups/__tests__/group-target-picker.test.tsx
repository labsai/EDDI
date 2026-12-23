import { afterAll, afterEach, beforeAll, describe, expect, it } from "vitest";
import { fireEvent, screen, waitFor } from "@testing-library/react";
import { http, HttpResponse } from "msw";
import { setupServer } from "msw/node";
import { renderWithProviders } from "@eddi/app-kit/test/test-utils";
import { handlers } from "@eddi/app-kit/test/mocks/handlers";
import { GroupAdvancedEditor } from "@eddi/app-kit/components/groups/group-advanced-editor";
import type { AgentGroupConfiguration } from "@eddi/app-kit/lib/api/groups";

/**
 * `dynamicAgents.allowedGroupTargets`: the teams members may start with
 * `delegate_to_group`. Absent or empty means none (the backend's
 * `DynamicAgentToolsProvider` does not assemble the tool), picked from the real
 * team list, and every other key of `dynamicAgents` survives the save.
 */
const server = setupServer(...handlers);
beforeAll(() => server.listen({ onUnhandledRequest: "bypass" }));
afterEach(() => server.resetHandlers());
afterAll(() => server.close());

const DYNAMIC = {
  enabled: true,
  allowCreation: false,
  allowRecruitment: false,
  allowDelegation: true,
  maxCreatedAgentsPerDiscussion: 5,
  maxRecruitedAgentsPerDiscussion: 10,
  maxDelegationsPerTask: 2,
  maxDelegationDepth: 3,
  delegationTimeoutSeconds: 60,
  allowedDelegationTargets: ["agent-9"],
  allowedProviders: [],
  allowedModels: {},
  inheritParentModel: true,
  lifecyclePolicy: "EPHEMERAL" as const,
};

function makeConfig(dynamic: object | undefined, agentTimeoutSeconds = 180): AgentGroupConfiguration {
  return {
    name: "G", description: "", style: "ROUND_TABLE", maxRounds: 1, members: [], moderatorAgentId: null, phases: null,
    protocol: { agentTimeoutSeconds, onAgentFailure: "SKIP", maxRetries: 2, onMemberUnavailable: "SKIP" },
    ...(dynamic ? { dynamicAgents: dynamic } : {}),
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

describe("Handoff target in the collaboration settings", () => {
  it("is chosen by name; a stored team outside the list stays and is marked", async () => {
    const seen = renderAndCapture({
      ...makeConfig(undefined),
      handoffConfig: { targets: [{ alias: "old", groupId: "gone" }] },
    });
    await waitFor(() => expect(screen.getByTestId("group-select")).toBeEnabled());
    const select = screen.getByTestId("group-select") as HTMLSelectElement;
    expect(select.selectedOptions[0]).toHaveTextContent("gone (Not among the teams you can see)");
    fireEvent.change(select, { target: { value: "grp2" } });
    expect(select.selectedOptions[0]).toHaveTextContent("Strategy Debate");
    save();
    await waitFor(() => expect(seen.body).toBeDefined());
    expect(seen.body!.handoffConfig!.targets![0]).toMatchObject({ alias: "old", groupId: "grp2" });
  });
});

describe("Handoff target while the team list is not there", () => {
  const stored = { ...makeConfig(undefined), handoffConfig: { targets: [{ alias: "old", groupId: "gone" }] } };

  it("waits with a disabled list, never a text field that is swapped away while typing", async () => {
    renderAndCapture(stored);
    expect(screen.getByTestId("group-select-loading")).toBeDisabled();
    expect(screen.queryByTestId("group-select-id")).not.toBeInTheDocument();
    await waitFor(() => expect(screen.getByTestId("group-select")).toBeEnabled());
  });

  it("lets the id be typed when the list is refused", async () => {
    server.use(http.get("*/groupstore/groups/descriptors", () => new HttpResponse(null, { status: 403 })));
    renderAndCapture(stored);
    expect(await screen.findByTestId("group-select-id")).toHaveValue("gone");
  });
});

describe("GroupTargetPicker in the collaboration settings", () => {
  it("offers real teams by name, never the team itself, and saves the id beside the other keys", async () => {
    const seen = renderAndCapture(makeConfig(DYNAMIC));
    expect(screen.getByTestId("group-target-none")).toBeInTheDocument();
    const add = await screen.findByTestId("group-target-add");
    const labels = [...(add as HTMLSelectElement).options].map((o) => o.textContent);
    expect(labels).toContain("Strategy Debate");
    expect(labels).not.toContain("Product Review Panel"); // grp1 is the team being edited
    fireEvent.change(add, { target: { value: "grp2" } });
    expect(screen.getByTestId("group-target-grp2")).toHaveTextContent("Strategy Debate");
    save();
    await waitFor(() => expect(seen.body).toBeDefined());
    expect(seen.body!.dynamicAgents).toEqual({ ...DYNAMIC, allowedGroupTargets: ["grp2"] });
  });

  it("removing the last team drops the key", async () => {
    const seen = renderAndCapture(makeConfig({ ...DYNAMIC, allowedGroupTargets: ["grp2"] }));
    fireEvent.click(await screen.findByTestId("group-target-remove-grp2"));
    save();
    await waitFor(() => expect(seen.body).toBeDefined());
    expect(seen.body!.dynamicAgents).toEqual(DYNAMIC);
  });

  it("keeps a stored team that is not in the list, and says so", async () => {
    const seen = renderAndCapture(makeConfig({ ...DYNAMIC, allowedGroupTargets: ["gone"] }));
    expect(await screen.findByTestId("group-target-unknown-gone")).toBeInTheDocument();
    save();
    await waitFor(() => expect(seen.body).toBeDefined());
    expect(seen.body!.dynamicAgents).toEqual({ ...DYNAMIC, allowedGroupTargets: ["gone"] });
  });

  it("explains why nothing can be picked while delegation is off, and creates no block", async () => {
    const seen = renderAndCapture(makeConfig(undefined));
    expect(screen.getByTestId("adv-group-targets-off")).toHaveTextContent("Has no effect yet");
    expect(screen.queryByTestId("group-target-picker")).not.toBeInTheDocument();
    save();
    await waitFor(() => expect(seen.body).toBeDefined());
    expect("dynamicAgents" in seen.body!).toBe(false);
  });

  it("warns when the wait is not shorter than the waiting member's own turn", async () => {
    renderAndCapture(makeConfig({ ...DYNAMIC, delegationTimeoutSeconds: 300, allowedGroupTargets: ["grp2"] }));
    expect(screen.getByTestId("group-target-wait-warning")).toHaveTextContent("300 seconds");
    expect(screen.getByTestId("group-target-wait-warning")).toHaveTextContent("180 seconds");
  });

  // Past the page cap the list is not all of them, so the rest must stay reachable.
  it("takes a typed id too when the list was cut off, for both pickers", async () => {
    server.use(
      http.get("*/groupstore/groups/descriptors", ({ request }) => {
        const page = Number(new URL(request.url).searchParams.get("index"));
        return HttpResponse.json(
          Array.from({ length: 100 }, (_, i) => ({
            resource: `eddi://ai.labs.group/groupstore/groups/t${page}-${i}?version=1`,
            name: `Team ${page}-${i}`,
            description: "",
            lastModifiedOn: 1,
          })),
        );
      }),
    );
    const seen = renderAndCapture({
      ...makeConfig(DYNAMIC),
      handoffConfig: { targets: [{ alias: "old", groupId: "gone" }] },
    });
    fireEvent.change(await screen.findByTestId("group-target-typed", {}, { timeout: 10_000 }), {
      target: { value: " beyond-the-cap " },
    });
    fireEvent.click(screen.getByTestId("group-target-typed-add"));
    // Not "you cannot see it": the list cannot tell.
    expect(screen.queryByTestId("group-target-unknown-beyond-the-cap")).not.toBeInTheDocument();
    fireEvent.change(screen.getByTestId("group-select-id"), { target: { value: "another-one" } });
    expect(screen.getByTestId("group-select")).toHaveValue("another-one");
    save();
    await waitFor(() => expect(seen.body).toBeDefined());
    expect(seen.body!.dynamicAgents!.allowedGroupTargets).toEqual(["beyond-the-cap"]);
    expect(seen.body!.handoffConfig!.targets![0]).toMatchObject({ groupId: "another-one" });
  });

  it("says a refused list is refused, and offers a retry for any other failure", async () => {
    server.use(http.get("*/groupstore/groups/descriptors", () => new HttpResponse(null, { status: 403 })));
    renderAndCapture(makeConfig(DYNAMIC));
    const alert = await screen.findByTestId("group-target-error");
    expect(alert).toHaveTextContent("not allowed to list teams");
    expect(screen.queryByTestId("group-target-retry")).not.toBeInTheDocument();
  });
});
