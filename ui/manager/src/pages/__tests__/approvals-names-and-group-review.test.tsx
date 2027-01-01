import { describe, it, expect } from "vitest";
import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { http, HttpResponse } from "msw";
import { server } from "@eddi/app-kit/test/mocks/server";
import { renderWithProviders } from "@eddi/app-kit/test/test-utils";
import { ApprovalsPage } from "@/pages/approvals";

/**
 * The inbox is where an approver decides WITHOUT the surrounding page, so each
 * row has to say who it belongs to, and a group verdict has to be reviewable.
 */

const base = {
  pausedAt: "2026-07-01T10:00:00.000Z",
  pauseReason: "Needs sign-off",
  timeoutPolicy: "WAIT_INDEFINITELY",
  pauseType: "RULE",
  userId: "u1",
};

function serve({
  regular = [],
  groups = [],
}: {
  regular?: Record<string, unknown>[];
  groups?: Record<string, unknown>[];
}) {
  server.use(
    http.get("*/agents/pending-approvals", () => HttpResponse.json(regular)),
    http.get("*/groups/pending-approvals", () => HttpResponse.json(groups)),
    http.get("*/agentstore/agents/descriptors", () =>
      HttpResponse.json([
        { resource: "eddi://ai.labs.agent/agentstore/agents/agent-a?version=1", name: "Billing Bot", description: "", createdOn: 1, lastModifiedOn: 1 },
        { resource: "eddi://ai.labs.agent/agentstore/agents/agent-b?version=3", name: "Refund Bot", description: "", createdOn: 1, lastModifiedOn: 1 },
      ]),
    ),
    http.get("*/groupstore/groups/descriptors", () =>
      HttpResponse.json([
        { resource: "eddi://ai.labs.group/groupstore/groups/grp1?version=2", name: "Launch Council", description: "", createdOn: 1, lastModifiedOn: 1 },
      ]),
    ),
  );
}

describe("ApprovalsPage — which agent or group is this?", () => {
  it("leads each row with the agent's name, so two rows with similar ids can be told apart", async () => {
    serve({
      regular: [
        { ...base, conversationId: "conv-awaiting-1", agentId: "agent-a" },
        { ...base, conversationId: "conv-awaiting-2", agentId: "agent-b" },
      ],
    });
    renderWithProviders(<ApprovalsPage />);

    expect(await screen.findByTestId("name-conv-awaiting-1")).toHaveTextContent("Billing Bot");
    expect(screen.getByTestId("name-conv-awaiting-2")).toHaveTextContent("Refund Bot");
    // The column header is translated, not a bare "ID".
    expect(screen.getByRole("columnheader", { name: "Conversation" })).toBeInTheDocument();
    expect(screen.queryByRole("columnheader", { name: "ID" })).not.toBeInTheDocument();
  });

  it("searches by agent and group name", async () => {
    serve({
      regular: [
        { ...base, conversationId: "conv-awaiting-1", agentId: "agent-a" },
        { ...base, conversationId: "conv-awaiting-2", agentId: "agent-b" },
      ],
      groups: [{ ...base, conversationId: "gc-1", groupId: "grp1" }],
    });
    renderWithProviders(<ApprovalsPage />);
    await screen.findByTestId("name-conv-awaiting-1");
    await screen.findByTestId("name-gc-1");

    await userEvent.type(screen.getByTestId("approval-search"), "refund");
    await waitFor(() => {
      expect(screen.queryByTestId("name-conv-awaiting-1")).not.toBeInTheDocument();
    });
    expect(screen.getByTestId("name-conv-awaiting-2")).toBeInTheDocument();

    await userEvent.clear(screen.getByTestId("approval-search"));
    await userEvent.type(screen.getByTestId("approval-search"), "council");
    await waitFor(() => {
      expect(screen.queryByTestId("name-conv-awaiting-2")).not.toBeInTheDocument();
    });
    expect(screen.getByTestId("name-gc-1")).toHaveTextContent("Launch Council");
  });

  it("names the member whose turn it is, not their raw id", async () => {
    serve({
      groups: [{ ...base, conversationId: "gc-turn", groupId: "grp1", pauseType: "HUMAN_TURN", pendingMemberId: "member-ana" }],
    });
    server.use(
      http.get("*/groupstore/groups/grp1", () =>
        HttpResponse.json({
          name: "Launch Council",
          style: "ROUND_TABLE",
          members: [{ agentId: "member-ana", displayName: "Ana Alvarez", memberType: "HUMAN" }],
        }),
      ),
    );
    renderWithProviders(<ApprovalsPage />);
    expect(await screen.findByText(/Waiting on Ana Alvarez to speak/)).toBeInTheDocument();
  });

  it("words a tie-break row so it also fits a vote that missed quorum", async () => {
    serve({
      groups: [
        {
          ...base,
          conversationId: "gc-tie",
          groupId: "grp1",
          pauseType: "HUMAN_TURN",
          pendingKind: "TIE_BREAK",
          pendingMemberId: "member-ana",
          pauseReason: "Vote did not reach quorum — waiting for Ana Alvarez to decide",
        },
      ],
    });
    server.use(
      http.get("*/groupstore/groups/grp1", () =>
        HttpResponse.json({
          name: "Launch Council",
          style: "CUSTOM",
          members: [{ agentId: "member-ana", displayName: "Ana Alvarez", memberType: "HUMAN" }],
        }),
      ),
    );
    renderWithProviders(<ApprovalsPage />);
    const reason = await screen.findByTestId("human-turn-reason-gc-tie");
    expect(reason).toHaveAttribute("data-reason-kind", "tie-break");
    // The resolved member name is data, not copy: the row names the decider.
    await waitFor(() => expect(reason).toHaveTextContent("Ana Alvarez"));
    expect(screen.queryByText(/tied vote/)).not.toBeInTheDocument();
  });

  it("lays the table out as cards on a phone, so the actions sit with their row", async () => {
    serve({ regular: [{ ...base, conversationId: "conv-1", agentId: "agent-a" }] });
    renderWithProviders(<ApprovalsPage />);
    const table = await screen.findByTestId("approval-queue-table");
    expect(table.className).toContain("max-xl:block");
    expect(table.querySelector("thead")!.className).toContain("max-xl:hidden");
  });
});

describe("ApprovalsPage — reviewing a group pause", () => {
  it("shows the phase and the latest entries, and decides with a note", async () => {
    const sent: { body: { decision?: { verdict?: string; note?: string } } | null } = { body: null };
    serve({ groups: [{ ...base, conversationId: "gc-1", groupId: "grp1" }] });
    server.use(
      // As the backend answers a caller who holds only eddi-approver: the
      // conversation read is closed to that role (403), and the approval
      // status serves the whole discussion with detail=full while it awaits
      // approval.
      http.get("*/groups/grp1/conversations/gc-1", () => new HttpResponse(null, { status: 403 })),
      http.get("*/groups/:groupId/conversations/gc-1/approval-status", ({ request }) =>
        new URL(request.url).searchParams.get("detail") === "full"
          ? HttpResponse.json({
              id: "gc-1",
              groupId: "grp1",
              state: "AWAITING_APPROVAL",
              originalQuestion: "Should we ship on Friday?",
              pausedPhaseName: "Synthesis",
              pausedAt: base.pausedAt,
              transcript: [
                { speakerAgentId: "a", speakerDisplayName: "Ana", content: "Friday is risky.", phaseIndex: 0, phaseName: "Opinion", type: "OPINION", timestamp: "t", errorReason: null, targetAgentId: null },
              ],
            })
          : HttpResponse.json({ groupConversationId: "gc-1", state: "AWAITING_APPROVAL", pausedAt: base.pausedAt, pauseType: "RULE" }),
      ),
      http.post("*/groups/:groupId/conversations/:gcId/approve", async ({ request }) => {
        sent.body = (await request.json()) as typeof sent.body;
        return new HttpResponse(null, { status: 204 });
      }),
    );
    renderWithProviders(<ApprovalsPage />);

    await userEvent.click(await screen.findByTestId("review-gc-1"));
    const context = await screen.findByTestId("group-review-context-gc-1");
    await waitFor(() => expect(context).toHaveTextContent("Should we ship on Friday?"));
    expect(context).toHaveTextContent("Synthesis");
    expect(within(context).getByTestId("group-review-entries")).toHaveTextContent("Friday is risky.");

    // The banner inside the review is the one with the note field.
    const row = screen.getByTestId("group-review-row-gc-1");
    await userEvent.click(within(row).getByTestId("toggle-note"));
    await userEvent.type(within(row).getByTestId("approval-note"), "Ship after the freeze lifts");
    await userEvent.click(within(row).getByTestId("approve-button"));
    await userEvent.click(within(screen.getByRole("dialog")).getByRole("button", { name: "Approve" }));

    await waitFor(() => expect(sent.body?.decision?.verdict).toBe("APPROVED"));
    expect(sent.body?.decision?.note).toBe("Ship after the freeze lifts");
  });
  it("holds Approve until the stored discussion is the one paused for approval", async () => {
    // The pending list can be ahead of the stored discussion it names. Until the
    // discussion itself says AWAITING_APPROVAL there are no phase or task
    // particulars to decide from, so the row offers only Reject and Cancel.
    serve({ groups: [{ ...base, conversationId: "gc-1", groupId: "grp1" }] });
    server.use(
      http.get("*/groups/:groupId/conversations/gc-1/approval-status", ({ request }) =>
        new URL(request.url).searchParams.get("detail") === "full"
          ? HttpResponse.json({
              id: "gc-1",
              groupId: "grp1",
              state: "IN_PROGRESS",
              originalQuestion: "Should we ship on Friday?",
              transcript: [],
            })
          : // The summary the shared mock answers: the pending list still names it.
            HttpResponse.json({ state: "AWAITING_APPROVAL", pausedAt: base.pausedAt, pauseType: "PHASE" }),
      ),
    );
    renderWithProviders(<ApprovalsPage />);

    await userEvent.click(await screen.findByTestId("review-gc-1"));
    const row = await screen.findByTestId("group-review-row-gc-1");
    await waitFor(() => expect(within(row).getByTestId("approval-details-pending")).toBeInTheDocument());
    expect(within(row).getByTestId("approve-button")).toBeDisabled();
    expect(within(row).getByTestId("reject-button")).not.toBeDisabled();
  });
});

describe("ApprovalsPage — a human turn's group", () => {
  it("is never asked for without a version, which the server refuses", async () => {
    const reads: string[] = [];
    server.events.on("request:start", ({ request }) => {
      const url = new URL(request.url);
      if (/\/groupstore\/groups\/grp1$/.test(url.pathname)) reads.push(url.search);
    });
    serve({ groups: [{ ...base, conversationId: "gc-1", groupId: "grp1", pauseType: "HUMAN_TURN", pendingMemberId: "agent-a" }] });
    renderWithProviders(<ApprovalsPage />);
    await waitFor(() => expect(reads).toContain("?version=2"));
    expect(reads).not.toContain("");
    server.events.removeAllListeners("request:start");
  });
});
