import { afterEach, describe, expect, it, vi } from "vitest";
import { fireEvent, screen, waitFor } from "@testing-library/react";
import { http, HttpResponse } from "msw";
import { toast } from "sonner";
import { renderPage, userEvent } from "@eddi/app-kit/test/test-utils";
import { server } from "@eddi/app-kit/test/mocks/server";
import { AgentDetailPage } from "@/pages/agent-detail";
import { openTab } from "./open-tab";

/**
 * Under a finite timeout policy an approval timeout that is not ISO-8601 is
 * kept out of the draft, and the field is marked. The save must be refused
 * while it is: otherwise the agent is stored with the PREVIOUS timeout (under
 * AUTO_APPROVE: gated actions approved after the old 15 minutes) while the
 * screen shows the typed one.
 */
const LATEST = 3;

function agentAtLatest(hitlConfig: Record<string, unknown> = { approvalTimeout: "PT15M", timeoutPolicy: "AUTO_APPROVE" }) {
  const bodies: Record<string, unknown>[] = [];
  server.use(
    http.get("*/agentstore/agents/:id/currentversion", ({ params }) =>
      params.id === "agent1" ? HttpResponse.json(LATEST) : undefined,
    ),
    http.get("*/agentstore/agents/:id", ({ params }) =>
      params.id === "agent1"
        ? HttpResponse.json({
            workflows: ["eddi://ai.labs.workflow/workflowstore/workflows/wf1?version=2"],
            channels: [],
            description: "Support agent",
            hitlConfig,
          })
        : undefined,
    ),
    http.put("*/agentstore/agents/:id", async ({ request }) => {
      bodies.push((await request.json()) as Record<string, unknown>);
      return new HttpResponse(null, {
        status: 200,
        headers: { Location: `eddi://ai.labs.agent/agentstore/agents/agent1?version=${LATEST + 1}` },
      });
    }),
  );
  return bodies;
}

afterEach(() => {
  vi.restoreAllMocks();
});

describe("AgentDetailPage: an invalid tool-approval timeout", () => {
  // The tool-approvals timeout has the same shape as the agent-level one: an
  // invalid entry never reaches the draft, so the save stored the seeded PT15M.
  it("refuses the save instead of storing the previous tool timeout, and saves once it is valid", async () => {
    const bodies = agentAtLatest({
      approvalTimeout: "PT15M",
      timeoutPolicy: "WAIT_INDEFINITELY",
      toolApprovals: { requireApproval: ["web_search"], timeoutPolicy: "AUTO_APPROVE", approvalTimeout: "PT15M" },
    });
    const errorToast = vi.spyOn(toast, "error").mockImplementation(() => "id");
    const user = userEvent.setup();
    renderPage("/manage/agentview/agent1", <AgentDetailPage />, "/manage/agentview/:id");
    await openTab("Safety & approvals");

    const timeout = await screen.findByTestId("hitl-tool-approval-timeout");
    fireEvent.change(timeout, { target: { value: "PT30M" } });
    fireEvent.blur(timeout);
    fireEvent.change(timeout, { target: { value: "24h" } });
    fireEvent.blur(timeout);

    await user.click(await screen.findByTestId("save-btn"));
    await waitFor(() => expect(errorToast).toHaveBeenCalled());
    expect(bodies).toEqual([]);

    fireEvent.change(timeout, { target: { value: "PT24H" } });
    fireEvent.blur(timeout);
    await user.click(screen.getByTestId("save-btn"));
    await waitFor(() => expect(bodies).toHaveLength(1));
    expect((bodies[0]!.hitlConfig as { toolApprovals: unknown }).toolApprovals).toMatchObject({
      approvalTimeout: "PT24H",
      timeoutPolicy: "AUTO_APPROVE",
    });
  });
});

describe("AgentDetailPage: an invalid approval timeout", () => {
  it("refuses the save instead of storing the previous timeout, and saves once it is valid", async () => {
    const bodies = agentAtLatest();
    const errorToast = vi.spyOn(toast, "error").mockImplementation(() => "id");
    const user = userEvent.setup();
    renderPage("/manage/agentview/agent1", <AgentDetailPage />, "/manage/agentview/:id");
    await openTab("Safety & approvals");

    const timeout = await screen.findByTestId("hitl-approval-timeout");
    // A valid edit first, so there is something to save.
    fireEvent.change(timeout, { target: { value: "PT30M" } });
    // What a designer types for "a day": not ISO-8601, so it never reaches the draft.
    fireEvent.change(timeout, { target: { value: "24h" } });

    await user.click(await screen.findByTestId("save-btn"));

    await waitFor(() => expect(errorToast).toHaveBeenCalled());
    expect(bodies).toEqual([]);

    fireEvent.change(timeout, { target: { value: "PT24H" } });
    await user.click(screen.getByTestId("save-btn"));

    await waitFor(() => expect(bodies).toHaveLength(1));
    expect(bodies[0]!.hitlConfig).toMatchObject({ approvalTimeout: "PT24H", timeoutPolicy: "AUTO_APPROVE" });
  });
});
