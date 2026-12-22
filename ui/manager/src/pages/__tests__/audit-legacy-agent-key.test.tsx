import { describe, expect, it } from "vitest";
import { screen, waitFor, within } from "@testing-library/react";
import { http, HttpResponse } from "msw";
import { renderWithProviders, userEvent } from "@eddi/app-kit/test/test-utils";
import { AuditPage } from "@/pages/audit";
import { server } from "@eddi/app-kit/test/mocks/server";
import { auditVerdict, type AuditEntryProblem, type AuditVerificationReport } from "@/lib/api/audit-verify";

/**
 * `AGENT_KEY_LEGACY`: an agent signature that verified, under a key the agent
 * has superseded since or one below the minimum signature algorithm now in
 * force. It is old evidence, not a finding: a trail whose only such entries are
 * legacy ones is still verified, and the entries are marked so an auditor can
 * tell which they are.
 */

function report(overrides: Partial<AuditVerificationReport> = {}): AuditVerificationReport {
  return {
    scope: "conversation",
    scopeId: "conv1",
    signingEnabled: true,
    entriesChecked: 4,
    valid: 4,
    recovered: 0,
    recoverySkipped: 0,
    invalid: 0,
    unsigned: 0,
    agentSignatureUnproven: 0,
    chainStatus: "INTACT",
    missingSequences: [],
    undeliveredSequences: [],
    duplicateSequences: [],
    problems: [],
    verifiedAt: "2026-09-26T10:00:00Z",
    ...overrides,
  };
}

const LEGACY: AuditEntryProblem = {
  entryId: "audit-2",
  conversationId: "conv1",
  sequence: 1,
  timestamp: "2026-09-26T10:00:00Z",
  status: "AGENT_KEY_LEGACY",
  hmacVersion: "v5",
};

async function showVerdictFor(body: AuditVerificationReport) {
  server.use(http.get("*/auditstore/verify/:conversationId", () => HttpResponse.json(body)));
  renderWithProviders(<AuditPage />, { initialRoute: "/manage/audit" });
  const user = userEvent.setup();
  await user.click(screen.getByTestId("mode-conversation"));
  await user.type(screen.getByTestId("conversation-input"), "conv1");
  await user.click(screen.getByTestId("search-button"));
  await screen.findByTestId("audit-timeline");
  await waitFor(() => expect(screen.getByTestId("integrity-banner").dataset.verdict).not.toBe("loading"));
  return screen.getByTestId("integrity-banner");
}

describe("audit — agent signatures under a legacy key", () => {
  it("keeps the trail verified, and says that some signatures are under a legacy key", async () => {
    const banner = await showVerdictFor(report({ valid: 3, agentSignatureLegacy: 1, problems: [LEGACY] }));

    expect(banner.dataset.verdict).toBe("verified");
    expect(within(banner).getByTestId("integrity-legacy-keys")).toBeInTheDocument();
  });

  it("marks the entry as a legacy key, not as unverified and not as tampered", async () => {
    await showVerdictFor(report({ valid: 3, agentSignatureLegacy: 1, problems: [LEGACY] }));

    const entry = screen.getByTestId("audit-entry-audit-2");
    expect(within(entry).getByTestId("entry-verify-legacy-key")).toBeInTheDocument();
    expect(within(entry).queryByTestId("entry-verify-unproven")).not.toBeInTheDocument();
    expect(within(entry).queryByTestId("entry-verify-invalid")).not.toBeInTheDocument();
  });

  it("says nothing about legacy keys when there are none", async () => {
    const banner = await showVerdictFor(report());

    expect(banner.dataset.verdict).toBe("verified");
    expect(within(banner).queryByTestId("integrity-legacy-keys")).not.toBeInTheDocument();
  });

  it("does not let a legacy key hide a revoked one next to it", () => {
    const revoked: AuditEntryProblem = { ...LEGACY, entryId: "audit-3", sequence: 2, status: "AGENT_KEY_REVOKED" };

    expect(auditVerdict(report({ valid: 2, agentSignatureLegacy: 1, agentSignatureUnproven: 1, problems: [LEGACY, revoked] }))).toBe(
      "unverified",
    );
    expect(auditVerdict(report({ valid: 3, agentSignatureLegacy: 1, problems: [LEGACY] }))).toBe("verified");
  });

  it("reads a report from a backend that predates the count as having none", () => {
    expect(auditVerdict(report({ agentSignatureLegacy: undefined }))).toBe("verified");
  });
});
