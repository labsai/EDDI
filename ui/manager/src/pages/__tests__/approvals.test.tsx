import { describe, it, expect, vi } from "vitest";
import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { http, HttpResponse } from "msw";
import { server } from "@eddi/app-kit/test/mocks/server";
import { renderWithProviders } from "@eddi/app-kit/test/test-utils";
import { ApprovalsPage } from "@/pages/approvals";
import { AuthContext, GUEST_CONTEXT } from "@eddi/app-kit/components/auth/auth-context";
import type { PendingApprovalSummary } from "@eddi/app-kit/lib/api/hitl";

function mockInbox(regular: PendingApprovalSummary[]) {
  server.use(
    http.get("*/agents/pending-approvals", () => HttpResponse.json(regular)),
    http.get("*/groups/pending-approvals", () => HttpResponse.json([])),
    // Each rule row's approval-status agrees with the row: a queue decision is
    // bound to the pause it was shown for, and re-reads it before resuming.
    ...regular
      .filter((item) => item.pauseType !== "TOOL_CALL")
      .map((item) =>
        http.get(`*/agents/${item.conversationId}/approval-status`, () =>
          HttpResponse.json({
            conversationId: item.conversationId,
            state: "AWAITING_HUMAN",
            pausedAt: item.pausedAt,
            pauseReason: item.pauseReason ?? "",
            pauseDetails: { type: "RULE", reason: item.pauseReason ?? null, actions: [] },
          }),
        ),
      ),
  );
}

const rulePause: PendingApprovalSummary = {
  conversationId: "conv-rule-1",
  agentId: "agent-1",
  pausedAt: "2026-07-01T10:00:00.000Z",
  pauseReason: "Deletion needs sign-off",
  timeoutPolicy: "WAIT_INDEFINITELY",
  pauseType: "RULE",
};

const toolPause: PendingApprovalSummary = {
  conversationId: "conv-tool-1",
  agentId: "agent-1",
  pausedAt: "2026-07-01T10:05:00.000Z",
  pauseReason: "Approval required",
  timeoutPolicy: "AUTO_REJECT",
  pauseType: "TOOL_CALL",
  toolNames: ["sendEmail", "transfer_funds"],
};

describe("ApprovalsPage — tool-call pauses", () => {
  it("badges a TOOL_CALL pause and routes it to Review, not a blind quick-approve", async () => {
    mockInbox([toolPause]);
    renderWithProviders(<ApprovalsPage />);

    expect(await screen.findByTestId("tool-badge-conv-tool-1")).toBeInTheDocument();
    // Tool names replace the generic reason so the reviewer sees what's gated.
    // In words: the inbox is read, the identifiers stay on the approval card.
    expect(screen.getByText("Send email, Transfer funds")).toBeInTheDocument();
    // Safe: a Review link, and NO inline Approve/Reject that would approve blind.
    expect(screen.getByTestId("review-conv-tool-1")).toBeInTheDocument();
    expect(screen.queryByTestId("approve-conv-tool-1")).not.toBeInTheDocument();
    expect(screen.queryByTestId("reject-conv-tool-1")).not.toBeInTheDocument();
    // Cancel stays available.
    expect(screen.getByTestId("cancel-conv-tool-1")).toBeInTheDocument();
  });

  it("keeps inline Approve/Reject for a RULE pause and shows no tool badge", async () => {
    mockInbox([rulePause]);
    renderWithProviders(<ApprovalsPage />);

    expect(await screen.findByTestId("approve-conv-rule-1")).toBeInTheDocument();
    expect(screen.getByTestId("reject-conv-rule-1")).toBeInTheDocument();
    expect(screen.queryByTestId("tool-badge-conv-rule-1")).not.toBeInTheDocument();
    expect(screen.queryByTestId("review-conv-rule-1")).not.toBeInTheDocument();
  });

  it("shows the RBAC scope banner (all approvals under the no-auth guest context)", async () => {
    mockInbox([]);
    renderWithProviders(<ApprovalsPage />);
    // GUEST_CONTEXT has method "none" → useHasRole returns true → admin/approver scope.
    const scope = await screen.findByTestId("approvals-scope");
    expect(scope).toHaveTextContent(/all pending approvals/i);
  });
});

describe("ApprovalsPage — deciding a TOOL_CALL pause inline", () => {
  function mockApprovalStatus(overrides: Record<string, unknown> = {}) {
    server.use(
      http.get("*/agents/conv-tool-1/approval-status", () =>
        HttpResponse.json({
          conversationId: "conv-tool-1",
          state: "AWAITING_HUMAN",
          pausedAt: "2026-07-01T10:05:00.000Z",
          pauseReason: "Approval required",
          timeoutPolicy: "AUTO_REJECT",
          pauseDetails: {
            type: "TOOL_CALL",
            calls: [
              {
                callId: "call-1",
                toolName: "sendEmail",
                source: "builtin",
                arguments: '{"to":"ops@acme.com"}',
                argsTruncated: false,
                requestPinned: false,
              },
            ],
            executedUngatedCalls: [],
            outcomeUnknown: [],
          },
          ...overrides,
        }),
      ),
    );
  }

  it("expands in place on Review — no navigation, the pause reason and gated call appear inline", async () => {
    const user = userEvent.setup();
    mockInbox([toolPause]);
    mockApprovalStatus();
    renderWithProviders(<ApprovalsPage />);

    await user.click(await screen.findByTestId("review-conv-tool-1"));

    expect(await screen.findByTestId("tool-decision-row-conv-tool-1")).toBeInTheDocument();
    expect(screen.getByTestId("tool-call-approvals")).toBeInTheDocument();
    expect(screen.getByTestId("tool-call-call-1")).toHaveTextContent("sendEmail");
    // Still on the inbox — the whole point is not having to leave it.
    expect(screen.getByTestId("approval-queue-table")).toBeInTheDocument();
  });

  it("Close collapses the panel again", async () => {
    const user = userEvent.setup();
    mockInbox([toolPause]);
    mockApprovalStatus();
    renderWithProviders(<ApprovalsPage />);

    await user.click(await screen.findByTestId("review-conv-tool-1"));
    await screen.findByTestId("tool-decision-row-conv-tool-1");
    await user.click(screen.getByTestId("review-conv-tool-1"));

    expect(screen.queryByTestId("tool-decision-row-conv-tool-1")).not.toBeInTheDocument();
  });

  it("approving every gated call sends toolDecisions to resume — decided here, not linked elsewhere", async () => {
    const user = userEvent.setup();
    let resumeBody: unknown = null;
    server.use(
      http.post("*/agents/:conversationId/resume", async ({ request }) => {
        resumeBody = await request.json().catch(() => ({}));
        return new HttpResponse(null, { status: 200 });
      }),
    );
    mockInbox([toolPause]);
    mockApprovalStatus();
    renderWithProviders(<ApprovalsPage />);

    await user.click(await screen.findByTestId("review-conv-tool-1"));
    // One gated call: no per-call buttons, Approve + confirm is the whole flow.
    await screen.findByTestId("tool-call-call-1");
    expect(screen.queryByTestId("tool-approve-call-1")).not.toBeInTheDocument();
    await user.click(screen.getByTestId("approve-button"));
    const dialog = await screen.findByRole("dialog");
    await user.click(within(dialog).getByRole("button", { name: "Approve" }));

    await waitFor(() =>
      expect(resumeBody).toMatchObject({
        verdict: "APPROVED",
        toolDecisions: { "call-1": { verdict: "APPROVED" } },
      }),
    );
  });

  it("rejecting the whole batch sends REJECTED with no toolDecisions", async () => {
    const user = userEvent.setup();
    let resumeBody: unknown = null;
    server.use(
      http.post("*/agents/:conversationId/resume", async ({ request }) => {
        resumeBody = await request.json().catch(() => ({}));
        return new HttpResponse(null, { status: 200 });
      }),
    );
    mockInbox([toolPause]);
    mockApprovalStatus();
    renderWithProviders(<ApprovalsPage />);

    await user.click(await screen.findByTestId("review-conv-tool-1"));
    await user.click(await screen.findByTestId("reject-button"));
    const dialog = await screen.findByRole("dialog");
    await user.click(within(dialog).getByRole("button", { name: "Reject" }));

    await waitFor(() => expect(resumeBody).toEqual({ verdict: "REJECTED" }));
  });

  it("cancelling from the expanded panel still confirms first, via the banner's own dialog", async () => {
    const user = userEvent.setup();
    const cancelSpy = vi.fn();
    server.use(
      http.post("*/agents/:conversationId/cancel", () => {
        cancelSpy();
        return new HttpResponse(null, { status: 200 });
      }),
    );
    mockInbox([toolPause]);
    mockApprovalStatus();
    renderWithProviders(<ApprovalsPage />);

    await user.click(await screen.findByTestId("review-conv-tool-1"));
    await user.click(await screen.findByTestId("cancel-button"));
    expect(cancelSpy).not.toHaveBeenCalled();

    const dialog = await screen.findByRole("dialog");
    await user.click(within(dialog).getByRole("button", { name: "Cancel conversation" }));
    await waitFor(() => expect(cancelSpy).toHaveBeenCalledTimes(1));
  });

  it("a lone gated call needs no per-call verdict: Approve is available straight away", async () => {
    // With ONE call on screen, Approve on the batch is explicit by itself. The
    // per-call review requirement is for two or more (see approval-banner tests).
    const user = userEvent.setup();
    mockInbox([toolPause]);
    mockApprovalStatus();
    renderWithProviders(<ApprovalsPage />);

    await user.click(await screen.findByTestId("review-conv-tool-1"));
    await screen.findByTestId("tool-call-call-1");

    expect(screen.getByTestId("approve-button")).toBeEnabled();
    expect(screen.queryByTestId("explicit-review-missing")).not.toBeInTheDocument();
  });

  it("shows the server-verified request preview when a call carries one", async () => {
    const user = userEvent.setup();
    mockInbox([toolPause]);
    mockApprovalStatus({
      pauseDetails: {
        type: "TOOL_CALL",
        calls: [
          {
            callId: "call-1",
            toolName: "createAgent",
            source: "http",
            arguments: '{"name":"billing"}',
            argsTruncated: false,
            requestPinned: true,
            requestPreview: {
              method: "POST",
              uri: "https://eddi.example.com/agentstore/agents",
              queryParams: {},
              headers: {},
              body: '{"name":"billing"}',
              bodyTruncated: false,
            },
          },
        ],
        executedUngatedCalls: [],
        outcomeUnknown: [],
      },
    });
    renderWithProviders(<ApprovalsPage />);

    await user.click(await screen.findByTestId("review-conv-tool-1"));

    expect(await screen.findByTestId("request-preview-call-1")).toHaveTextContent(
      /POST https:\/\/eddi\.example\.com\/agentstore\/agents/,
    );
  });

  it("names the conversation's user on the row and on the card", async () => {
    const user = userEvent.setup();
    mockInbox([{ ...toolPause, userId: "erin" }]);
    mockApprovalStatus();
    renderWithProviders(<ApprovalsPage />);

    expect(await screen.findByTestId("user-conv-tool-1")).toHaveTextContent("erin");
    await user.click(screen.getByTestId("review-conv-tool-1"));
    expect(await screen.findByTestId("approval-conversation-user")).toHaveTextContent("erin");
  });

  it("warns that another user's call goes out with the approver's credentials", async () => {
    const user = userEvent.setup();
    mockInbox([{ ...toolPause, userId: "erin" }]);
    mockApprovalStatus({
      pauseDetails: {
        type: "TOOL_CALL",
        calls: [
          {
            callId: "call-1",
            toolName: "deployAgent",
            source: "http",
            arguments: "{}",
            argsTruncated: false,
            requestPinned: true,
            requestPreview: {
              method: "POST",
              uri: "http://127.0.0.1:7070/administration/production/deploy/a1",
              queryParams: {},
              headers: { Authorization: "<REDACTED>" },
              body: null,
              bodyTruncated: false,
            },
          },
        ],
        executedUngatedCalls: [],
        outcomeUnknown: [],
      },
    });
    renderWithProviders(
      <AuthContext.Provider
        value={{
          ...GUEST_CONTEXT,
          method: "keycloak",
          roles: ["eddi-admin"],
          user: { username: "admin", firstName: "", lastName: "", email: "", fullName: "" },
        }}
      >
        <ApprovalsPage />
      </AuthContext.Provider>,
    );

    await user.click(await screen.findByTestId("review-conv-tool-1"));
    expect(await screen.findByTestId("approval-your-credentials")).toBeInTheDocument();
  });
});

describe("ApprovalsPage — confirmation gate on irreversible queue actions", () => {
  it("Approve on a RULE pause confirms first; the resume fires only after confirming", async () => {
    const user = userEvent.setup();
    let resumeBody: unknown = null;
    server.use(
      http.post("*/agents/:conversationId/resume", async ({ request }) => {
        resumeBody = await request.json().catch(() => ({}));
        return new HttpResponse(null, { status: 200 });
      }),
    );
    mockInbox([rulePause]);
    renderWithProviders(<ApprovalsPage />);

    await user.click(await screen.findByTestId("approve-conv-rule-1"));
    // A single click must NOT resume the conversation.
    expect(resumeBody).toBeNull();

    // A confirmation dialog is shown.
    const dialog = await screen.findByRole("dialog");
    expect(within(dialog).getByText("Approve and resume this conversation?")).toBeInTheDocument();

    await user.click(within(dialog).getByRole("button", { name: "Approve" }));
    await waitFor(() => expect(resumeBody).toEqual({ verdict: "APPROVED" }));
  });

  it("Reject confirms first; nothing is sent until the reviewer confirms", async () => {
    const user = userEvent.setup();
    const resumeSpy = vi.fn();
    server.use(
      http.post("*/agents/:conversationId/resume", async ({ request }) => {
        resumeSpy(await request.json().catch(() => ({})));
        return new HttpResponse(null, { status: 200 });
      }),
    );
    mockInbox([rulePause]);
    renderWithProviders(<ApprovalsPage />);

    await user.click(await screen.findByTestId("reject-conv-rule-1"));
    expect(resumeSpy).not.toHaveBeenCalled();

    const dialog = await screen.findByRole("dialog");
    await user.click(within(dialog).getByRole("button", { name: "Reject" }));
    await waitFor(() => expect(resumeSpy).toHaveBeenCalledWith({ verdict: "REJECTED" }));
  });

  it("dismissing the Reject confirmation does not send a decision", async () => {
    const user = userEvent.setup();
    const resumeSpy = vi.fn();
    server.use(
      http.post("*/agents/:conversationId/resume", () => {
        resumeSpy();
        return new HttpResponse(null, { status: 200 });
      }),
    );
    mockInbox([rulePause]);
    renderWithProviders(<ApprovalsPage />);

    await user.click(await screen.findByTestId("reject-conv-rule-1"));
    const dialog = await screen.findByRole("dialog");
    await user.click(within(dialog).getByRole("button", { name: "Go back" }));

    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
    expect(resumeSpy).not.toHaveBeenCalled();
  });

  it("Cancel confirms first; the cancel endpoint fires only after confirming", async () => {
    const user = userEvent.setup();
    const cancelSpy = vi.fn();
    server.use(
      http.post("*/agents/:conversationId/cancel", () => {
        cancelSpy();
        return new HttpResponse(null, { status: 200 });
      }),
    );
    mockInbox([rulePause]);
    renderWithProviders(<ApprovalsPage />);

    await user.click(await screen.findByTestId("cancel-conv-rule-1"));
    // A single click must NOT abort the conversation.
    expect(cancelSpy).not.toHaveBeenCalled();

    const dialog = await screen.findByRole("dialog");
    await user.click(within(dialog).getByRole("button", { name: "Cancel conversation" }));
    await waitFor(() => expect(cancelSpy).toHaveBeenCalledTimes(1));
  });
});

describe("ApprovalsPage — an expanded row verifies the pause it shows", () => {
  it("does not offer Approve when approval-status describes a different pause than the row", async () => {
    const user = userEvent.setup();
    server.use(
      http.get("*/agents/pending-approvals", () => HttpResponse.json([toolPause])),
      http.get("*/groups/pending-approvals", () => HttpResponse.json([])),
      http.get("*/agents/conv-tool-1/approval-status", () =>
        HttpResponse.json({
          conversationId: "conv-tool-1",
          state: "AWAITING_HUMAN",
          pausedAt: "2026-07-01T09:00:00.000Z",
          pauseId: String(Date.parse("2026-07-01T09:00:00.000Z")),
          pauseDetails: {
            type: "TOOL_CALL",
            calls: [{ callId: "old-call", toolName: "sendEmail", source: "builtin", arguments: "{}", argsTruncated: false, requestPinned: false }],
            executedUngatedCalls: [],
            outcomeUnknown: [],
          },
        }),
      ),
    );
    renderWithProviders(<ApprovalsPage />);

    await user.click(await screen.findByTestId("review-conv-tool-1"));
    expect(await screen.findByTestId("approval-details-pending")).toBeInTheDocument();
    expect(screen.queryByTestId("tool-call-old-call")).not.toBeInTheDocument();
    expect(screen.getByTestId("approve-button")).toBeDisabled();
  });
});

describe("ApprovalsPage — capped 1:1 inbox", () => {
  // Regression: the 1:1 list is fetched with limit=200 and the endpoint has no
  // offset, so the 201st pending approval was silently invisible.
  it("says more are pending when the list comes back at the cap", async () => {
    mockInbox(
      Array.from({ length: 200 }, (_, i) => ({
        ...toolPause,
        conversationId: `conv-cap-${i}`,
      })),
    );
    renderWithProviders(<ApprovalsPage />);

    expect(await screen.findByTestId("approvals-regular-truncated")).toBeInTheDocument();
  }, 60_000);

  it("says nothing below the cap", async () => {
    mockInbox([toolPause]);
    renderWithProviders(<ApprovalsPage />);

    expect(await screen.findByTestId("tool-badge-conv-tool-1")).toBeInTheDocument();
    expect(screen.queryByTestId("approvals-regular-truncated")).not.toBeInTheDocument();
  });
});
