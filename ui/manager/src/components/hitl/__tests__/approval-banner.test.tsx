import { describe, it, expect, vi } from "vitest";
import { fireEvent, screen, act, within } from "@testing-library/react";
import { renderWithProviders } from "@eddi/app-kit/test/test-utils";
import { ApprovalBanner } from "@/components/hitl/approval-banner";
import type { ToolCallPauseDetails } from "@eddi/app-kit/lib/api/hitl";

/** A two-call TOOL_CALL pause fixture. */
function toolPause(overrides: Partial<ToolCallPauseDetails> = {}): ToolCallPauseDetails {
  return {
    type: "TOOL_CALL",
    calls: [
      { callId: "c1", toolName: "sendEmail", source: "mcp", arguments: '{"to":"[REDACTED]"}', argsTruncated: false, gateReason: "mcp:*", requestPinned: false },
      { callId: "c2", toolName: "transfer_funds", source: "builtin", arguments: '{"amount":100}', argsTruncated: false, gateReason: "transfer_*", requestPinned: false },
    ],
    executedUngatedCalls: [],
    outcomeUnknown: [],
    ...overrides,
  };
}

/** Click a labelled button inside the confirmation dialog (Approve/Reject/Cancel).
 *  Every Approve/Reject/Cancel is gated behind this confirm step, so the tests
 *  drive it explicitly and also verify nothing fired on the first click. */
function confirmInDialog(name: string | RegExp) {
  const dialog = screen.getByRole("dialog");
  fireEvent.click(within(dialog).getByRole("button", { name }));
}

describe("ApprovalBanner", () => {
  it("shows why a rule demands the approval, and offers no amendment on that call only", () => {
    const pause = toolPause();
    pause.calls[0] = {
      ...pause.calls[0]!,
      gateReason: "mandatory:tool-call-guardrail",
      mandatoryReasonCode: "tool-call-guardrail",
      mandatorySummary: "Refunds above 100 need a person.",
    };
    renderWithProviders(<ApprovalBanner surface="regular" pauseDetails={pause} onDecide={vi.fn()} />);

    expect(screen.getByTestId("tool-mandatory-c1")).toHaveTextContent("Refunds above 100 need a person.");
    expect(screen.queryByTestId("tool-amend-toggle-c1")).not.toBeInTheDocument();
    expect(screen.queryByTestId("tool-mandatory-c2")).not.toBeInTheDocument();
    expect(screen.getByTestId("tool-amend-toggle-c2")).toBeInTheDocument();
  });

  it("submits an APPROVED decision (no note, no task approvals) on the regular surface", () => {
    const onDecide = vi.fn();
    renderWithProviders(<ApprovalBanner surface="regular" onDecide={onDecide} />);

    fireEvent.click(screen.getByTestId("approve-button"));
    // Nothing fires on the first click — a confirmation is shown instead.
    expect(onDecide).not.toHaveBeenCalled();
    confirmInDialog("Approve");
    expect(onDecide).toHaveBeenCalledWith("APPROVED", undefined, undefined);
  });

  it("submits a REJECTED decision", () => {
    const onDecide = vi.fn();
    renderWithProviders(<ApprovalBanner surface="regular" onDecide={onDecide} />);

    fireEvent.click(screen.getByTestId("reject-button"));
    expect(onDecide).not.toHaveBeenCalled();
    confirmInDialog("Reject");
    expect(onDecide).toHaveBeenCalledWith("REJECTED", undefined, undefined);
  });

  it("passes the trimmed note when one is entered", () => {
    const onDecide = vi.fn();
    renderWithProviders(<ApprovalBanner surface="regular" onDecide={onDecide} />);

    fireEvent.click(screen.getByTestId("toggle-note"));
    fireEvent.change(screen.getByTestId("approval-note"), { target: { value: "  looks good  " } });
    fireEvent.click(screen.getByTestId("approve-button"));
    confirmInDialog("Approve");

    expect(onDecide).toHaveBeenCalledWith("APPROVED", "looks good", undefined);
  });

  it("invokes onCancel when the cancel button is clicked and confirmed", () => {
    const onCancel = vi.fn();
    renderWithProviders(<ApprovalBanner surface="regular" onDecide={vi.fn()} onCancel={onCancel} />);

    fireEvent.click(screen.getByTestId("cancel-button"));
    // Cancel aborts in-flight work — must not fire on the first click.
    expect(onCancel).not.toHaveBeenCalled();
    confirmInDialog("Cancel conversation");
    expect(onCancel).toHaveBeenCalledTimes(1);
  });

  it("does not render the per-task UI without TASK granularity", () => {
    renderWithProviders(
      <ApprovalBanner surface="group" pendingTaskIds={["t1"]} onDecide={vi.fn()} />,
    );
    expect(screen.queryByTestId("task-approve-t1")).not.toBeInTheDocument();
  });

  it("sends an explicit verdict for every pending task, defaulting untoggled ones (TASK granularity)", () => {
    const onDecide = vi.fn();
    renderWithProviders(
      <ApprovalBanner
        surface="group"
        granularity="TASK"
        pendingTaskIds={["t1", "t2"]}
        onDecide={onDecide}
      />,
    );

    // Reject t2 individually, leave t1 untoggled, then approve overall.
    fireEvent.click(screen.getByTestId("task-reject-t2"));
    fireEvent.click(screen.getByTestId("approve-button"));
    confirmInDialog("Approve");

    expect(onDecide).toHaveBeenCalledWith("APPROVED", undefined, {
      t1: "APPROVED",
      t2: "REJECTED",
    });
  });

  it("Reject All marks every pending task REJECTED", () => {
    const onDecide = vi.fn();
    renderWithProviders(
      <ApprovalBanner
        surface="group"
        granularity="TASK"
        pendingTaskIds={["t1", "t2"]}
        onDecide={onDecide}
      />,
    );

    fireEvent.click(screen.getByTestId("reject-all-tasks"));
    fireEvent.click(screen.getByTestId("reject-button"));
    confirmInDialog("Reject");

    expect(onDecide).toHaveBeenCalledWith("REJECTED", undefined, {
      t1: "REJECTED",
      t2: "REJECTED",
    });
  });

  it("shows a live countdown that ticks down and flips to Overdue", () => {
    vi.useFakeTimers();
    vi.setSystemTime(new Date("2026-01-01T00:00:00.000Z"));
    try {
      renderWithProviders(
        <ApprovalBanner
          surface="group"
          pausedAt="2026-01-01T00:00:00.000Z"
          approvalTimeout="PT1M"
          timeoutPolicy="AUTO_REJECT"
          onDecide={vi.fn()}
        />,
      );

      // Before the deadline: a "Remaining: …" chip is shown, not "Overdue".
      expect(screen.getByText(/Remaining:/)).toBeInTheDocument();
      expect(screen.queryByText("Overdue")).not.toBeInTheDocument();

      // Advance past the 1-minute deadline — the 1s interval flips it to Overdue.
      act(() => {
        vi.advanceTimersByTime(65_000);
      });
      expect(screen.getByText("Overdue")).toBeInTheDocument();
      expect(screen.queryByText(/Remaining:/)).not.toBeInTheDocument();
    } finally {
      vi.useRealTimers();
    }
  });

  it("disables Approve (not Reject/Cancel) while pause details are still loading", () => {
    const onDecide = vi.fn();
    renderWithProviders(
      <ApprovalBanner surface="regular" pauseDetailsPending onDecide={onDecide} onCancel={vi.fn()} />,
    );
    expect(screen.getByTestId("approve-button")).toBeDisabled();
    expect(screen.getByTestId("reject-button")).not.toBeDisabled();
    expect(screen.getByTestId("cancel-button")).not.toBeDisabled();
    expect(screen.getByTestId("approval-details-pending")).toBeInTheDocument();
    // Reject stays safe with details unknown (it rejects everything) — still gated by confirm.
    fireEvent.click(screen.getByTestId("reject-button"));
    confirmInDialog("Reject");
    expect(onDecide).toHaveBeenCalledWith("REJECTED", undefined, undefined);
  });

  // ── Confirmation gate (regression for one-click irreversible actions) ──
  describe("confirmation gate", () => {
    it("Approve on a RULE pause confirms before resuming (not one-click)", () => {
      const onDecide = vi.fn();
      renderWithProviders(<ApprovalBanner surface="regular" onDecide={onDecide} />);

      fireEvent.click(screen.getByTestId("approve-button"));
      expect(onDecide).not.toHaveBeenCalled();
      // A confirmation dialog is presented.
      expect(screen.getByRole("dialog")).toBeInTheDocument();
      expect(screen.getByText("Approve and resume this conversation?")).toBeInTheDocument();

      confirmInDialog("Approve");
      expect(onDecide).toHaveBeenCalledTimes(1);
    });

    it("Reject confirms and does not fire until confirmed", () => {
      const onDecide = vi.fn();
      renderWithProviders(<ApprovalBanner surface="regular" onDecide={onDecide} />);

      fireEvent.click(screen.getByTestId("reject-button"));
      expect(onDecide).not.toHaveBeenCalled();
      expect(screen.getByText("Reject this request? The conversation will not proceed.")).toBeInTheDocument();

      confirmInDialog("Reject");
      expect(onDecide).toHaveBeenCalledTimes(1);
    });

    it("dismissing the confirmation does not fire the action", () => {
      const onDecide = vi.fn();
      renderWithProviders(<ApprovalBanner surface="regular" onDecide={onDecide} />);

      fireEvent.click(screen.getByTestId("approve-button"));
      confirmInDialog("Go back");
      expect(onDecide).not.toHaveBeenCalled();
    });

    it("Approve on a TOOL_CALL pause confirms and lists the gated tool names", () => {
      const onDecide = vi.fn();
      renderWithProviders(
        <ApprovalBanner surface="regular" pauseDetails={toolPause()} onDecide={onDecide} />,
      );

      fireEvent.click(screen.getByTestId("approve-button"));
      // Real tools have NOT run yet.
      expect(onDecide).not.toHaveBeenCalled();
      const dialog = screen.getByRole("dialog");
      // The confirmation summarizes which tool(s) will execute.
      // In words, not identifiers: the card itself still shows the exact names.
      expect(within(dialog).getByText(/Send email, Transfer funds/)).toBeInTheDocument();
      expect(within(dialog).getByText(/cannot be undone/i)).toBeInTheDocument();

      fireEvent.click(within(dialog).getByRole("button", { name: "Approve" }));
      expect(onDecide).toHaveBeenCalledWith("APPROVED", undefined, undefined, undefined);
    });
  });

  describe("TOOL_CALL pause", () => {
    it("renders each gated call's tool name, source, gate reason and redacted arguments", () => {
      renderWithProviders(
        <ApprovalBanner surface="regular" pauseDetails={toolPause()} onDecide={vi.fn()} />,
      );
      expect(screen.getByTestId("approval-banner")).toHaveAttribute("data-pause-type", "TOOL_CALL");
      expect(screen.getByTestId("tool-label-c1")).toHaveTextContent("Send email");
      expect(screen.getByTestId("tool-name-c1")).toHaveTextContent("sendEmail");
      expect(screen.getByTestId("tool-label-c2")).toHaveTextContent("Transfer funds");
      expect(screen.getByTestId("tool-name-c2")).toHaveTextContent("transfer_funds");
      expect(screen.getByText("mcp:*")).toBeInTheDocument();
      // Readable label/value rows by default…
      expect(screen.getByTestId("tool-args-fields-c1-to")).toHaveTextContent("To");
      expect(screen.getByTestId("tool-args-fields-c1-to")).toHaveTextContent("[REDACTED]");
      // …and the JSON one click away.
      fireEvent.click(screen.getByTestId("tool-args-view-formatted-c1"));
      expect(screen.getByTestId("tool-args-c1")).toHaveTextContent('"to": "[REDACTED]"');
    });

    it("prefills the amendment with the call's arguments; an untouched copy is a plain approval", () => {
      const onDecide = vi.fn();
      renderWithProviders(
        <ApprovalBanner surface="regular" pauseDetails={toolPause()} onDecide={onDecide} />,
      );
      fireEvent.click(screen.getByTestId("tool-amend-toggle-c2"));
      expect((screen.getByTestId("tool-amend-c2") as HTMLTextAreaElement).value).toBe('{\n  "amount": 100\n}');
      fireEvent.click(screen.getByTestId("approve-button"));
      confirmInDialog("Approve");
      expect(onDecide).toHaveBeenLastCalledWith("APPROVED", undefined, undefined, undefined);
    });

    it("edit-on-approve: changing a prefilled value sends it as the amendment", () => {
      const onDecide = vi.fn();
      renderWithProviders(
        <ApprovalBanner surface="regular" pauseDetails={toolPause()} onDecide={onDecide} />,
      );
      fireEvent.click(screen.getByTestId("tool-amend-toggle-c2"));
      fireEvent.change(screen.getByTestId("tool-amend-c2"), { target: { value: '{\n  "amount": 50\n}' } });
      fireEvent.click(screen.getByTestId("approve-button"));
      confirmInDialog("Approve");
      expect(onDecide).toHaveBeenLastCalledWith("APPROVED", undefined, undefined, {
        c2: { verdict: "APPROVED", amendedArguments: '{\n  "amount": 50\n}' },
      });
    });

    it("refuses an amendment that still carries the redaction marker, which REST would run verbatim", () => {
      const onDecide = vi.fn();
      renderWithProviders(
        <ApprovalBanner
          surface="regular"
          pauseDetails={toolPause({
            calls: [
              { callId: "c1", toolName: "sendEmail", source: "mcp", arguments: '{"to":"a@b.c","token":"<REDACTED>"}', argsTruncated: false, gateReason: "mcp:*", requestPinned: false },
            ],
          })}
          onDecide={onDecide}
        />,
      );
      fireEvent.click(screen.getByTestId("tool-amend-toggle-c1"));
      fireEvent.change(screen.getByTestId("tool-amend-c1"), {
        target: { value: '{"to":"ops@acme.com","token":"<REDACTED>"}' },
      });
      fireEvent.click(screen.getByTestId("approve-button"));
      confirmInDialog("Approve");
      expect(onDecide).not.toHaveBeenCalled();
      expect(screen.getByText(/still contain <REDACTED>/)).toBeInTheDocument();
    });

    it("approving with no per-call changes sends no toolDecisions (calls inherit APPROVED)", () => {
      const onDecide = vi.fn();
      renderWithProviders(
        <ApprovalBanner surface="regular" pauseDetails={toolPause()} onDecide={onDecide} />,
      );
      fireEvent.click(screen.getByTestId("approve-button"));
      confirmInDialog("Approve");
      expect(onDecide).toHaveBeenCalledWith("APPROVED", undefined, undefined, undefined);
    });

    it("rejecting one call then approving the batch sends a per-call REJECTED override", () => {
      const onDecide = vi.fn();
      renderWithProviders(
        <ApprovalBanner surface="regular" pauseDetails={toolPause()} onDecide={onDecide} />,
      );
      fireEvent.click(screen.getByTestId("tool-reject-c2"));
      fireEvent.click(screen.getByTestId("approve-button"));
      confirmInDialog("Approve");
      expect(onDecide).toHaveBeenCalledWith("APPROVED", undefined, undefined, {
        c2: { verdict: "REJECTED" },
      });
    });

    it("keeps an explicit rejection of a call whose provider-chosen id is __proto__", () => {
      // Assigned onto a plain {} that key re-prototypes the object instead of
      // becoming an entry, so the rejection was missing from the JSON sent and
      // the backend read the absent call as approved.
      const onDecide = vi.fn();
      renderWithProviders(
        <ApprovalBanner
          surface="regular"
          pauseDetails={toolPause({
            calls: [
              { callId: "__proto__", toolName: "transfer_funds", source: "builtin", arguments: "{}", argsTruncated: false, gateReason: "transfer_*", requestPinned: false },
              { callId: "c2", toolName: "sendEmail", source: "mcp", arguments: "{}", argsTruncated: false, gateReason: "mcp:*", requestPinned: false },
            ],
          })}
          onDecide={onDecide}
        />,
      );
      fireEvent.click(screen.getByTestId("tool-reject-__proto__"));
      fireEvent.click(screen.getByTestId("approve-button"));
      confirmInDialog("Approve");
      const decisions = onDecide.mock.calls[0]![3] as Record<string, unknown>;
      expect(Object.keys(decisions)).toEqual(["__proto__"]);
      expect(JSON.stringify(decisions)).toBe('{"__proto__":{"verdict":"REJECTED"}}');
    });

    it("rejecting the batch is all-or-nothing (no contradictory per-call approvals sent)", () => {
      const onDecide = vi.fn();
      renderWithProviders(
        <ApprovalBanner surface="regular" pauseDetails={toolPause()} onDecide={onDecide} />,
      );
      // Even if a call was individually toggled APPROVED, Reject rejects the batch.
      fireEvent.click(screen.getByTestId("tool-approve-c1"));
      fireEvent.click(screen.getByTestId("reject-button"));
      confirmInDialog("Reject");
      expect(onDecide).toHaveBeenCalledWith("REJECTED", undefined, undefined, undefined);
    });

    it("sends amendedArguments for an approved call when valid JSON is entered", () => {
      const onDecide = vi.fn();
      renderWithProviders(
        <ApprovalBanner surface="regular" pauseDetails={toolPause()} onDecide={onDecide} />,
      );
      fireEvent.click(screen.getByTestId("tool-amend-toggle-c1"));
      fireEvent.change(screen.getByTestId("tool-amend-c1"), {
        target: { value: '{"to":"ops@acme.com"}' },
      });
      fireEvent.click(screen.getByTestId("approve-button"));
      confirmInDialog("Approve");
      expect(onDecide).toHaveBeenCalledWith("APPROVED", undefined, undefined, {
        c1: { verdict: "APPROVED", amendedArguments: '{"to":"ops@acme.com"}' },
      });
    });

    it("blocks submission and shows an error when amended arguments are not a JSON object", () => {
      const onDecide = vi.fn();
      renderWithProviders(
        <ApprovalBanner surface="regular" pauseDetails={toolPause()} onDecide={onDecide} />,
      );
      fireEvent.click(screen.getByTestId("tool-amend-toggle-c1"));
      fireEvent.change(screen.getByTestId("tool-amend-c1"), { target: { value: "not json" } });
      fireEvent.click(screen.getByTestId("approve-button"));
      confirmInDialog("Approve");
      expect(onDecide).not.toHaveBeenCalled();
      expect(screen.getByTestId("approval-submit-error")).toBeInTheDocument();
    });

    it("does not offer amendment for a call whose arguments were truncated", () => {
      const details = toolPause({
        calls: [
          { callId: "c1", toolName: "bulkUpdate", source: "http", arguments: "{…}", argsTruncated: true, gateReason: "http:*", requestPinned: false },
        ],
      });
      renderWithProviders(
        <ApprovalBanner surface="regular" pauseDetails={details} onDecide={vi.fn()} />,
      );
      expect(screen.queryByTestId("tool-amend-toggle-c1")).not.toBeInTheDocument();
      expect(screen.getByTestId("tool-args-badge-c1")).toHaveTextContent("arguments truncated");
      expect(screen.getByTestId("tool-args-not-shown-c1")).toHaveTextContent(/too large to show in full/);
    });

    it("says why a call whose arguments are not one JSON object will not run", () => {
      const details = toolPause({
        calls: [
          { callId: "c1", toolName: "pay", source: "mcp", arguments: '{"a":1} x', argsTruncated: true, argsNotShownReason: "NOT_ONE_JSON_OBJECT", gateReason: "mcp:*", requestPinned: false },
        ],
      });
      renderWithProviders(
        <ApprovalBanner surface="regular" pauseDetails={details} onDecide={vi.fn()} />,
      );
      expect(screen.getByTestId("tool-args-badge-c1")).toHaveTextContent("not shown reliably");
      expect(screen.getByTestId("tool-args-not-shown-c1")).toHaveTextContent(/not one clean JSON object/);
      expect(screen.queryByTestId("tool-amend-toggle-c1")).not.toBeInTheDocument();
    });

    it("surfaces executedUngatedCalls and the outcome-unknown warning", () => {
      const details = toolPause({
        calls: [
          { callId: "c1", toolName: "sendEmail", source: "mcp", arguments: "{}", argsTruncated: false, gateReason: "mcp:*", requestPinned: false },
        ],
        executedUngatedCalls: ["getCurrentDateTime"],
        outcomeUnknown: ["c1"],
      });
      renderWithProviders(
        <ApprovalBanner surface="regular" pauseDetails={details} onDecide={vi.fn()} />,
      );
      expect(screen.getByTestId("executed-ungated")).toHaveTextContent("getCurrentDateTime");
      expect(screen.getByTestId("outcome-unknown")).toBeInTheDocument();
    });

    it("does not render the tool UI for a RULE pause", () => {
      renderWithProviders(
        <ApprovalBanner
          surface="regular"
          pauseDetails={{ type: "RULE", reason: "Deletion needs sign-off", actions: ["PAUSE_CONVERSATION"] }}
          onDecide={vi.fn()}
        />,
      );
      expect(screen.queryByTestId("tool-call-approvals")).not.toBeInTheDocument();
      expect(screen.getByTestId("approval-banner")).toHaveAttribute("data-pause-type", "RULE");
    });

    it("always shows the redaction caveat, regardless of requireExplicitPerCall", () => {
      renderWithProviders(
        <ApprovalBanner surface="regular" pauseDetails={toolPause()} onDecide={vi.fn()} />,
      );
      // The marker must be the one the backend actually emits
      // (`RequestRedactor.REDACTED` / `SecretRedactionFilter` = "<REDACTED>").
      // This asserted "[REDACTED]", pinning the wrong string in place: the
      // caveat tells an approver which text to look for, and that text never
      // appears in any payload.
      expect(screen.getByTestId("redaction-caveat")).toHaveTextContent("<REDACTED>");
    });

    it("renders renderCallExtra content for each call", () => {
      renderWithProviders(
        <ApprovalBanner
          surface="regular"
          pauseDetails={toolPause()}
          onDecide={vi.fn()}
          renderCallExtra={(call) => <span data-testid={`extra-${call.callId}`}>POST /agentstore/agents</span>}
        />,
      );
      expect(screen.getByTestId("extra-c1")).toBeInTheDocument();
      expect(screen.getByTestId("extra-c2")).toBeInTheDocument();
    });
  });

  describe("a send-out whose preview was cut", () => {
    const sendMail = (bodyTruncated: boolean) =>
      toolPause({
        calls: [
          {
            callId: "s1", toolName: "sendMail", source: "email", arguments: "{}", argsTruncated: false, gateReason: "email-sendout:approval",
            requestPinned: true,
            requestPreview: { method: "SENDMAIL", uri: "mailto:jane@customer.com", queryParams: {}, headers: {}, body: "…", bodyTruncated },
          },
        ],
      });

    it("cannot be approved: part of the mail was never seen", () => {
      renderWithProviders(<ApprovalBanner surface="regular" pauseDetails={sendMail(true)} onDecide={vi.fn()} />);
      expect(screen.getByTestId("approve-button")).toBeDisabled();
      expect(screen.getByTestId("approval-blocked")).toHaveTextContent("cannot be approved unseen");
      expect(screen.getByTestId("reject-button")).not.toBeDisabled();
    });

    it("is approvable when the whole mail is shown", () => {
      renderWithProviders(<ApprovalBanner surface="regular" pauseDetails={sendMail(false)} onDecide={vi.fn()} />);
      expect(screen.queryByTestId("approval-blocked")).not.toBeInTheDocument();
    });
  });

  describe("blockedCalls — a refusal, not a warning", () => {
    const blocked = [{ callId: "c1", reason: "This modifies the operator's own agent." }];

    it("disables Approve outright while a call is blocked", () => {
      // The distinction from every other signal on this banner: an escalation
      // flag informs, this one takes the decision away. It exists for the single
      // write that would remove the approval gate itself.
      renderWithProviders(
        <ApprovalBanner surface="regular" pauseDetails={toolPause()} onDecide={vi.fn()} blockedCalls={blocked} />,
      );
      expect(screen.getByTestId("approve-button")).toBeDisabled();
    });

    it("says why, as an alert rather than styled text", () => {
      // An approver who loses Approve without explanation assumes the UI is
      // broken and goes looking for another way to do the same thing.
      renderWithProviders(
        <ApprovalBanner surface="regular" pauseDetails={toolPause()} onDecide={vi.fn()} blockedCalls={blocked} />,
      );
      const alert = screen.getByTestId("approval-blocked");
      expect(alert).toHaveAttribute("role", "alert");
      expect(alert).toHaveTextContent("This modifies the operator's own agent.");
    });

    it("still allows Reject, so a blocked pause is never a dead end", () => {
      renderWithProviders(
        <ApprovalBanner surface="regular" pauseDetails={toolPause()} onDecide={vi.fn()} blockedCalls={blocked} />,
      );
      expect(screen.getByTestId("reject-button")).not.toBeDisabled();
    });

    it("blocks the whole batch, not just the offending call", () => {
      // Per-call verdicts are submitted together; approving "the rest" would
      // still run the batch containing the write being refused.
      const onDecide = vi.fn();
      renderWithProviders(
        <ApprovalBanner surface="regular" pauseDetails={toolPause()} onDecide={onDecide} blockedCalls={blocked} />,
      );
      fireEvent.click(screen.getByTestId("approve-button"));
      expect(onDecide).not.toHaveBeenCalled();
    });

    it("leaves Approve available when nothing is blocked", () => {
      // The mirror direction, so the pairing is not vacuous: a regression that
      // blocked everything would pass every test above.
      renderWithProviders(
        <ApprovalBanner surface="regular" pauseDetails={toolPause()} onDecide={vi.fn()} blockedCalls={[]} />,
      );
      expect(screen.getByTestId("approve-button")).not.toBeDisabled();
      expect(screen.queryByTestId("approval-blocked")).not.toBeInTheDocument();
    });
  });

  describe("requireExplicitPerCall", () => {
    it("disables Approve until every call has an explicit verdict", () => {
      renderWithProviders(
        <ApprovalBanner surface="regular" pauseDetails={toolPause()} onDecide={vi.fn()} requireExplicitPerCall />,
      );
      expect(screen.getByTestId("approve-button")).toBeDisabled();
      expect(screen.getByTestId("explicit-review-missing")).toBeInTheDocument();
    });

    it("enables Approve once EVERY call has been explicitly toggled", () => {
      const onDecide = vi.fn();
      renderWithProviders(
        <ApprovalBanner surface="regular" pauseDetails={toolPause()} onDecide={onDecide} requireExplicitPerCall />,
      );
      fireEvent.click(screen.getByTestId("tool-approve-c1"));
      // Still missing c2 — must stay disabled.
      expect(screen.getByTestId("approve-button")).toBeDisabled();

      fireEvent.click(screen.getByTestId("tool-approve-c2"));
      expect(screen.getByTestId("approve-button")).not.toBeDisabled();
      expect(screen.queryByTestId("explicit-review-missing")).not.toBeInTheDocument();

      // The per-call review IS the confirmation: no dialog for a multi-call batch.
      fireEvent.click(screen.getByTestId("approve-button"));
      expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
      expect(onDecide).toHaveBeenCalledWith("APPROVED", undefined, undefined, {
        c1: { verdict: "APPROVED" },
        c2: { verdict: "APPROVED" },
      });
    });

    // Approve being withheld is only fair if the approver can see WHY. Without
    // these two markers the per-call buttons read as decoration and a disabled
    // Approve reads as a broken button.
    it("counts down what is left to decide, and marks the calls that are", () => {
      renderWithProviders(
        <ApprovalBanner surface="regular" pauseDetails={toolPause()} onDecide={vi.fn()} requireExplicitPerCall />,
      );
      expect(screen.getByTestId("per-call-progress")).toHaveTextContent("0 of 2 decided");
      expect(screen.getByTestId("tool-call-c1")).toHaveAttribute("data-awaiting", "true");

      fireEvent.click(screen.getByTestId("tool-reject-c1"));
      expect(screen.getByTestId("per-call-progress")).toHaveTextContent("1 of 2 decided");
      // A rejection is a decision: the row stops asking for one.
      expect(screen.getByTestId("tool-call-c1")).not.toHaveAttribute("data-awaiting");
      expect(screen.getByTestId("tool-call-c2")).toHaveAttribute("data-awaiting", "true");
    });

    it("shows no progress badge when per-call review is not required", () => {
      renderWithProviders(
        <ApprovalBanner surface="regular" pauseDetails={toolPause()} onDecide={vi.fn()} />,
      );
      expect(screen.queryByTestId("per-call-progress")).not.toBeInTheDocument();
      expect(screen.getByTestId("tool-call-c1")).not.toHaveAttribute("data-awaiting");
    });

    it("un-reviewing a call (toggling it back off) re-disables Approve", () => {
      renderWithProviders(
        <ApprovalBanner surface="regular" pauseDetails={toolPause()} onDecide={vi.fn()} requireExplicitPerCall />,
      );
      fireEvent.click(screen.getByTestId("tool-approve-c1"));
      fireEvent.click(screen.getByTestId("tool-approve-c2"));
      expect(screen.getByTestId("approve-button")).not.toBeDisabled();

      // Toggling an already-selected verdict off is the existing "un-toggle"
      // behavior (see the onToggle handler) — Approve must track it live.
      fireEvent.click(screen.getByTestId("tool-approve-c2"));
      expect(screen.getByTestId("approve-button")).toBeDisabled();
    });

    it("Reject stays available regardless — rejecting the batch needs no per-call review", () => {
      const onDecide = vi.fn();
      renderWithProviders(
        <ApprovalBanner surface="regular" pauseDetails={toolPause()} onDecide={onDecide} requireExplicitPerCall />,
      );
      expect(screen.getByTestId("reject-button")).not.toBeDisabled();
      fireEvent.click(screen.getByTestId("reject-button"));
      confirmInDialog("Reject");
      expect(onDecide).toHaveBeenCalledWith("REJECTED", undefined, undefined, undefined);
    });

    it("does not affect a RULE pause, which has no per-call state to require", () => {
      const onDecide = vi.fn();
      renderWithProviders(
        <ApprovalBanner
          surface="regular"
          pauseDetails={{ type: "RULE", reason: "x", actions: [] }}
          onDecide={onDecide}
          requireExplicitPerCall
        />,
      );
      expect(screen.getByTestId("approve-button")).not.toBeDisabled();
    });

    it("defaults to off — existing callers (conversation-detail, discussion-transcript) keep sweep-approve", () => {
      renderWithProviders(
        <ApprovalBanner surface="regular" pauseDetails={toolPause()} onDecide={vi.fn()} />,
      );
      expect(screen.getByTestId("approve-button")).not.toBeDisabled();
      expect(screen.queryByTestId("explicit-review-missing")).not.toBeInTheDocument();
    });
  });
});

describe("a failed pause-details read must not be approvable", () => {
  // The regression this pins: when the read FAILS, pauseDetails is null — so
  // blockedCalls is empty, explicitReviewMissing is false, and every other
  // guard in the disabled list evaluates to "nothing to object to" precisely
  // BECAUSE we know nothing. Approve was left enabled, under a message saying
  // it couldn't be approved, and resumed the whole batch with no per-call
  // decisions — executing calls nobody had seen.
  it("disables Approve when the details failed to load", () => {
    const onDecide = vi.fn();
    renderWithProviders(
      <ApprovalBanner
        surface="regular"
        pauseReason="Creating a new agent"
        pauseDetails={null}
        pauseDetailsPending={false}
        pauseDetailsError
        onDecide={onDecide}
      />,
    );

    expect(screen.getByTestId("approval-details-error")).toBeInTheDocument();
    expect(screen.getByTestId("approve-button")).toBeDisabled();
  });

  it("still allows Reject, which is safe without knowing the detail", () => {
    renderWithProviders(
      <ApprovalBanner
        surface="regular"
        pauseReason="Creating a new agent"
        pauseDetails={null}
        pauseDetailsPending={false}
        pauseDetailsError
        onDecide={vi.fn()}
      />,
    );
    expect(screen.getByTestId("reject-button")).not.toBeDisabled();
  });

  it("offers a retry that calls back", () => {
    const onRetry = vi.fn();
    renderWithProviders(
      <ApprovalBanner
        surface="regular"
        pauseDetails={null}
        pauseDetailsPending={false}
        pauseDetailsError
        onRetryPauseDetails={onRetry}
        onDecide={vi.fn()}
      />,
    );
    fireEvent.click(screen.getByTestId("approval-details-retry"));
    expect(onRetry).toHaveBeenCalledTimes(1);
  });
});

describe("ApprovalBanner — a tool-call pause with nothing to review", () => {
  it("never enables Approve for a TOOL_CALL pause with zero calls", () => {
    renderWithProviders(
      <ApprovalBanner surface="regular" pauseDetails={toolPause({ calls: [] })} onDecide={vi.fn()} />,
    );
    expect(screen.getByTestId("approve-button")).toBeDisabled();
    expect(screen.getByTestId("approval-details-missing")).toBeInTheDocument();
    expect(screen.getByTestId("reject-button")).not.toBeDisabled();
  });

  it("also holds under requireExplicitPerCall, where 0 of 0 decided would otherwise read as complete", () => {
    renderWithProviders(
      <ApprovalBanner
        surface="regular"
        requireExplicitPerCall
        pauseDetails={toolPause({ calls: [] })}
        onDecide={vi.fn()}
      />,
    );
    expect(screen.getByTestId("approve-button")).toBeDisabled();
  });

  it("keeps Approve disabled when a tool call is expected but the details are absent", () => {
    renderWithProviders(
      <ApprovalBanner surface="regular" expectToolCall pauseDetails={null} onDecide={vi.fn()} />,
    );
    expect(screen.getByTestId("approve-button")).toBeDisabled();
    expect(screen.getByTestId("approval-details-missing")).toBeInTheDocument();
  });

  it("keeps Approve disabled when a tool call is expected but the details are a RULE pause", () => {
    renderWithProviders(
      <ApprovalBanner
        surface="regular"
        expectToolCall
        pauseDetails={{ type: "RULE", reason: "why", actions: [] }}
        onDecide={vi.fn()}
      />,
    );
    expect(screen.getByTestId("approve-button")).toBeDisabled();
  });

  it("does not stack the missing-details notice on the pending or error states", () => {
    const { rerender } = renderWithProviders(
      <ApprovalBanner surface="regular" expectToolCall pauseDetails={null} pauseDetailsPending onDecide={vi.fn()} />,
    );
    expect(screen.queryByTestId("approval-details-missing")).not.toBeInTheDocument();
    rerender(
      <ApprovalBanner surface="regular" expectToolCall pauseDetails={null} pauseDetailsError onDecide={vi.fn()} />,
    );
    expect(screen.queryByTestId("approval-details-missing")).not.toBeInTheDocument();
  });

  it("allows Approve when the expected tool call is present (and decided, if per-call review is on)", () => {
    renderWithProviders(
      <ApprovalBanner surface="regular" expectToolCall pauseDetails={toolPause()} onDecide={vi.fn()} />,
    );
    expect(screen.getByTestId("approve-button")).toBeEnabled();
    expect(screen.queryByTestId("approval-details-missing")).not.toBeInTheDocument();
  });

  it("leaves a plain RULE pause approvable when no tool call is expected (other callers unchanged)", () => {
    renderWithProviders(<ApprovalBanner surface="regular" pauseDetails={null} onDecide={vi.fn()} />);
    expect(screen.getByTestId("approve-button")).toBeEnabled();
  });
});

describe("ApprovalBanner — tool-call arguments display", () => {
  const nested = JSON.stringify({
    requestBody: JSON.stringify({ agentName: "Support", apiKey: "<REDACTED>" }),
  });
  const pause = (args = nested, argsTruncated = false) =>
    toolPause({
      calls: [
        { callId: "c1", toolName: "setupAgent", source: "http", arguments: args, argsTruncated, gateReason: "g", requestPinned: false },
      ],
    });

  it("shows a generated tool's nested requestBody as readable label/value rows by default", () => {
    renderWithProviders(<ApprovalBanner surface="regular" pauseDetails={pause()} onDecide={vi.fn()} />);
    expect(screen.getByTestId("tool-label-c1")).toHaveTextContent("Setup agent");
    expect(screen.getByTestId("tool-args-views-c1")).toHaveAttribute("data-view", "fields");
    const body = screen.getByTestId("tool-args-fields-c1-requestBody");
    expect(body).toHaveTextContent("Request body");
    expect(body).toHaveTextContent("Agent name");
    expect(body).toHaveTextContent("Support");
    expect(body).toHaveTextContent("Api key");
    expect(body).toHaveTextContent("<REDACTED>");
    expect(body.textContent).not.toContain('\\"');
  });

  it("shows nested JSON-in-JSON arguments expanded in the JSON view, with a wrapping <pre>", () => {
    renderWithProviders(<ApprovalBanner surface="regular" pauseDetails={pause()} onDecide={vi.fn()} />);
    fireEvent.click(screen.getByTestId("tool-args-view-formatted-c1"));
    const pre = screen.getByTestId("tool-args-c1");
    expect(pre.textContent).toContain('"agentName": "Support"');
    expect(pre.textContent).toContain('"<REDACTED>"');
    expect(pre.textContent).not.toContain('\\"');
    expect(pre.className).toContain("whitespace-pre-wrap");
    expect(pre.className).toContain("max-h-96");
  });

  it("switches to the exact raw text and back", () => {
    renderWithProviders(<ApprovalBanner surface="regular" pauseDetails={pause()} onDecide={vi.fn()} />);
    const views = screen.getByTestId("tool-args-views-c1");
    fireEvent.click(screen.getByTestId("tool-args-view-raw-c1"));
    expect(views).toHaveAttribute("data-view", "raw");
    expect(screen.getByTestId("tool-args-view-raw-c1")).toHaveAttribute("aria-pressed", "true");
    expect(screen.getByTestId("tool-args-c1").textContent).toBe(nested);
    fireEvent.click(screen.getByTestId("tool-args-view-formatted-c1"));
    expect(screen.getByTestId("tool-args-c1").textContent).toContain('"agentName": "Support"');
  });

  it("offers no view switch when the arguments are not JSON", () => {
    renderWithProviders(
      <ApprovalBanner surface="regular" pauseDetails={pause("not json")} onDecide={vi.fn()} />,
    );
    expect(screen.getByTestId("tool-args-c1").textContent).toBe("not json");
    expect(screen.queryByTestId("tool-args-views-c1")).not.toBeInTheDocument();
  });

  it("shows truncated arguments verbatim", () => {
    const truncated = '{"requestBody":"{\\"agentName\\":\\"Sup';
    renderWithProviders(
      <ApprovalBanner surface="regular" pauseDetails={pause(truncated, true)} onDecide={vi.fn()} />,
    );
    expect(screen.getByTestId("tool-args-c1").textContent).toBe(truncated);
    expect(screen.queryByTestId("tool-args-views-c1")).not.toBeInTheDocument();
  });

  it("submits the decision from the ORIGINAL arguments: an amendment goes out exactly as typed, and an untouched call carries none", () => {
    const onDecide = vi.fn();
    renderWithProviders(<ApprovalBanner surface="regular" pauseDetails={pause()} onDecide={onDecide} />);
    // Switching views must not leak into the payload.
    fireEvent.click(screen.getByTestId("tool-args-view-raw-c1"));
    fireEvent.click(screen.getByTestId("tool-args-view-formatted-c1"));
    fireEvent.click(screen.getByTestId("approve-button"));
    confirmInDialog("Approve");
    expect(onDecide).toHaveBeenLastCalledWith("APPROVED", undefined, undefined, undefined);

    const amended = '{"requestBody":"{\\"agentName\\":\\"Other\\"}"}';
    fireEvent.click(screen.getByTestId("tool-amend-toggle-c1"));
    fireEvent.change(screen.getByTestId("tool-amend-c1"), { target: { value: amended } });
    fireEvent.click(screen.getByTestId("approve-button"));
    confirmInDialog("Approve");
    expect(onDecide).toHaveBeenLastCalledWith("APPROVED", undefined, undefined, {
      c1: { verdict: "APPROVED", amendedArguments: amended },
    });
  });
});

describe("ApprovalBanner — fewest steps under requireExplicitPerCall", () => {
  const oneCall = (over: Partial<ToolCallPauseDetails["calls"][number]> = {}) =>
    toolPause({
      calls: [
        { callId: "c1", toolName: "setupAgent", source: "http", arguments: "{}", argsTruncated: false, gateReason: "g", requestPinned: false, ...over },
      ],
    });

  it("single call: no per-call buttons or progress chip, Approve then confirm, explicit per-call APPROVED", () => {
    const onDecide = vi.fn();
    renderWithProviders(
      <ApprovalBanner surface="regular" pauseDetails={oneCall()} onDecide={onDecide} requireExplicitPerCall />,
    );
    expect(screen.queryByTestId("tool-approve-c1")).not.toBeInTheDocument();
    expect(screen.queryByTestId("tool-reject-c1")).not.toBeInTheDocument();
    expect(screen.queryByTestId("per-call-progress")).not.toBeInTheDocument();
    expect(screen.queryByTestId("explicit-review-missing")).not.toBeInTheDocument();
    expect(screen.getByTestId("approve-button")).toHaveTextContent("Approve");
    fireEvent.click(screen.getByTestId("approve-button"));
    expect(onDecide).not.toHaveBeenCalled();
    confirmInDialog("Approve");
    expect(onDecide).toHaveBeenCalledWith("APPROVED", undefined, undefined, { c1: { verdict: "APPROVED" } });
  });

  it("single call: amended arguments ride along on the explicit decision", () => {
    const onDecide = vi.fn();
    renderWithProviders(
      <ApprovalBanner surface="regular" pauseDetails={oneCall()} onDecide={onDecide} requireExplicitPerCall />,
    );
    fireEvent.click(screen.getByTestId("tool-amend-toggle-c1"));
    fireEvent.change(screen.getByTestId("tool-amend-c1"), { target: { value: '{"a":1}' } });
    fireEvent.click(screen.getByTestId("approve-button"));
    confirmInDialog("Approve");
    expect(onDecide).toHaveBeenCalledWith("APPROVED", undefined, undefined, {
      c1: { verdict: "APPROVED", amendedArguments: '{"a":1}' },
    });
  });

  it("single call: an amendment identical to the shown arguments is a plain approval and carries no reason code", () => {
    const onDecide = vi.fn();
    renderWithProviders(
      <ApprovalBanner
        surface="regular"
        pauseDetails={{ ...oneCall({ arguments: '{"a":1}' }), reasonCodes: [{ code: "TONE", label: "Tone" }] }}
        onDecide={onDecide}
        requireExplicitPerCall
      />,
    );
    fireEvent.change(screen.getByTestId("reason-code"), { target: { value: "TONE" } });
    fireEvent.click(screen.getByTestId("tool-amend-toggle-c1"));
    fireEvent.change(screen.getByTestId("tool-amend-c1"), { target: { value: '{"a":1}' } });
    fireEvent.click(screen.getByTestId("approve-button"));
    confirmInDialog("Approve");
    expect(onDecide).toHaveBeenCalledWith("APPROVED", undefined, undefined, { c1: { verdict: "APPROVED" } });
  });

  it("single call: Reject still confirms and rejects the batch", () => {
    const onDecide = vi.fn();
    renderWithProviders(
      <ApprovalBanner surface="regular" pauseDetails={oneCall()} onDecide={onDecide} requireExplicitPerCall />,
    );
    fireEvent.click(screen.getByTestId("reject-button"));
    expect(onDecide).not.toHaveBeenCalled();
    confirmInDialog("Reject");
    expect(onDecide).toHaveBeenCalledWith("REJECTED", undefined, undefined, undefined);
  });

  it("single call: a blocked call, pending, error, or zero calls still disable Approve", () => {
    const { rerender } = renderWithProviders(
      <ApprovalBanner
        surface="regular"
        pauseDetails={oneCall()}
        onDecide={vi.fn()}
        requireExplicitPerCall
        blockedCalls={[{ callId: "c1", reason: "self-targeting" }]}
      />,
    );
    expect(screen.getByTestId("approve-button")).toBeDisabled();
    for (const extra of [{ pauseDetailsPending: true }, { pauseDetailsError: true }]) {
      rerender(
        <ApprovalBanner surface="regular" pauseDetails={oneCall()} onDecide={vi.fn()} requireExplicitPerCall {...extra} />,
      );
      expect(screen.getByTestId("approve-button")).toBeDisabled();
    }
    rerender(
      <ApprovalBanner surface="regular" pauseDetails={toolPause({ calls: [] })} onDecide={vi.fn()} requireExplicitPerCall expectToolCall />,
    );
    expect(screen.getByTestId("approve-button")).toBeDisabled();
  });

  it("multi call: the button reads Submit decisions, is disabled until all are decided, then submits with no dialog", () => {
    const onDecide = vi.fn();
    renderWithProviders(
      <ApprovalBanner surface="regular" pauseDetails={toolPause()} onDecide={onDecide} requireExplicitPerCall />,
    );
    const button = screen.getByTestId("approve-button");
    expect(button).toHaveTextContent("Submit decisions");
    expect(button).toBeDisabled();
    fireEvent.click(screen.getByTestId("tool-approve-c1"));
    expect(button).toBeDisabled();
    fireEvent.click(screen.getByTestId("tool-reject-c2"));
    expect(button).toBeEnabled();
    fireEvent.click(button);
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
    expect(onDecide).toHaveBeenCalledWith("APPROVED", undefined, undefined, {
      c1: { verdict: "APPROVED" },
      c2: { verdict: "REJECTED" },
    });
  });

  it("multi call: a blocked call keeps Submit disabled even when all are decided", () => {
    renderWithProviders(
      <ApprovalBanner
        surface="regular"
        pauseDetails={toolPause()}
        onDecide={vi.fn()}
        requireExplicitPerCall
        blockedCalls={[{ callId: "c2", reason: "no" }]}
      />,
    );
    fireEvent.click(screen.getByTestId("tool-approve-c1"));
    fireEvent.click(screen.getByTestId("tool-approve-c2"));
    expect(screen.getByTestId("approve-button")).toBeDisabled();
  });

  it("multi call: Reject the whole batch still confirms", () => {
    const onDecide = vi.fn();
    renderWithProviders(
      <ApprovalBanner surface="regular" pauseDetails={toolPause()} onDecide={onDecide} requireExplicitPerCall />,
    );
    fireEvent.click(screen.getByTestId("reject-button"));
    expect(onDecide).not.toHaveBeenCalled();
    confirmInDialog("Reject");
    expect(onDecide).toHaveBeenCalledWith("REJECTED", undefined, undefined, undefined);
  });

  it("without requireExplicitPerCall nothing changes: Approve + confirm, label Approve, per-call buttons shown", () => {
    const onDecide = vi.fn();
    renderWithProviders(<ApprovalBanner surface="regular" pauseDetails={oneCall()} onDecide={onDecide} />);
    expect(screen.getByTestId("tool-approve-c1")).toBeInTheDocument();
    expect(screen.getByTestId("approve-button")).toHaveTextContent("Approve");
    fireEvent.click(screen.getByTestId("approve-button"));
    expect(onDecide).not.toHaveBeenCalled();
    confirmInDialog("Approve");
    expect(onDecide).toHaveBeenCalledWith("APPROVED", undefined, undefined, undefined);
  });
});
