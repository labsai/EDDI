import { describe, it, expect, vi, afterEach } from "vitest";
import { screen, waitFor } from "@testing-library/react";
import { http, HttpResponse } from "msw";
import i18n from "@/i18n/config";
import { server } from "@eddi/app-kit/test/mocks/server";
import { renderWithProviders, userEvent } from "@eddi/app-kit/test/test-utils";
import { PolicySummarySection } from "@/components/channels/mail-control/policy-summary-section";
import { MAIL_CONTROL_SECTIONS } from "@/components/channels/mail-control/sections";
import type { MailControlContext } from "@/components/channels/mail-control/types";
import type { EmailPolicyStatement, EmailPolicyView } from "@/lib/api/channels";
import en from "@/i18n/locales/en.json";
import de from "@/i18n/locales/de.json";

function ctx(overrides: Partial<MailControlContext> = {}): MailControlContext {
  return {
    integrationId: "mail1",
    config: { name: "Support mailbox", channelType: "email", platformConfig: {}, targets: [], defaultTargetName: "support" },
    version: 4,
    access: { canView: true, canEdit: false, isApprover: false },
    disabled: false,
    onChanged: vi.fn(),
    ...overrides,
  };
}

function view(statements: EmailPolicyStatement[], version = 4): EmailPolicyView {
  return {
    version,
    mode: "conversation",
    emailControl: null,
    effective: {
      requireAuthentication: true,
      senderAllowlist: [],
      senderBlocklist: [],
      notAllowlisted: "drop",
      unauthenticated: "drop",
      rolesActive: true,
      replyReview: "never",
      sendOut: {
        enabled: false, outboundRecipients: [], approveInternal: "new", maxPerDay: 20, copyRequester: true,
        allowReplies: false, replyWindow: "P14D", internalDomains: [], reachable: false,
      },
    },
    targets: [],
    summary: { text: statements.map((s) => s.text).join(" "), statements },
  };
}

/** Every statement code EmailPolicySummary can emit, with params and the backend's English text. */
const BACKEND_STATEMENTS: EmailPolicyStatement[] = [
  { code: "senders.allowlistHeld", params: {}, text: "Only senders on the allowlist reach an agent; mail from unknown senders is held for review." },
  { code: "roles.reachAll", params: { role: "staff" }, text: "Role staff can reach every target." },
  { code: "roles.approvalActions", params: { role: "staff" }, text: "Role staff: their actions need approval." },
  { code: "roles.reachOnly", params: { role: "customer", targets: ["support"] }, text: "Role customer can reach only support." },
  { code: "roles.toolsOnly", params: { role: "customer", tools: ["kb_search", "faq", "orders"] }, text: "Role customer may use only these tools: kb_search, faq, and orders." },
  { code: "roles.unrestricted", params: { role: "default" }, text: "Other authenticated senders (role default) can reach every target, with the agent's own tools." },
  { code: "roles.noTools", params: { role: "anonymous" }, text: "Unauthenticated senders (role anonymous) may use no tools." },
  { code: "roles.cap", params: { role: "staff", n: 5 }, text: "Role staff: daily mail limit per sender 5." },
  { code: "targets.readOnlyTools", params: { target: "support", tools: ["kb_search"] }, text: "support: read-only tools that run without asking: kb_search." },
  { code: "replies.reviewExternal", params: {}, text: "A reply to an address outside the internal domains waits for review before it is sent." },
  { code: "sendOut.cap", params: { n: 7 }, text: "Daily send limit: 7." },
];

function serve(body: EmailPolicyView | ((version: number) => EmailPolicyView), status = 200) {
  let calls = 0;
  server.use(
    http.get("*/channelstore/channels/:id/email-policy", () => {
      calls += 1;
      if (status !== 200) return HttpResponse.json({ message: "boom" }, { status });
      return HttpResponse.json(typeof body === "function" ? body(calls) : body);
    }),
  );
  return () => calls;
}

afterEach(async () => {
  await i18n.changeLanguage("en");
});

describe("PolicySummarySection", () => {
  it("is registered first in the tab, fed by GET …/email-policy and read_email_policy, with no write", () => {
    const section = MAIL_CONTROL_SECTIONS[0]!;
    expect(section.id).toBe("policy");
    expect(section.rest).toEqual({ read: "GET /channelstore/channels/{id}/email-policy" });
    expect(section.mcp).toEqual({ read: ["read_email_policy"] });
  });

  it("renders each statement under its group, from the code — the English keys say what the backend says", async () => {
    serve(view(BACKEND_STATEMENTS));
    renderWithProviders(<PolicySummarySection ctx={ctx()} />);

    await screen.findByTestId("mail-control-policy");
    for (const group of ["senders", "roles", "targets", "replies", "sendOut"]) {
      expect(screen.getByTestId(`mail-control-policy-group-${group}`)).toBeInTheDocument();
    }
    for (const statement of BACKEND_STATEMENTS) {
      const item = screen.getAllByTestId(`mail-control-policy-statement-${statement.code}`).find((el) => el.textContent === statement.text);
      // Lists are joined by Intl.ListFormat; English joins three with an Oxford comma, as the fixture's text does.
      expect(item, `${statement.code}: ${statement.text}`).toBeDefined();
    }
    expect(screen.getByTestId("mail-control-policy-version").textContent).toContain("4");
  });

  it("renders in the reader's language, names untranslated", async () => {
    serve(view([{ code: "roles.reachOnly", params: { role: "customer", targets: ["support", "billing"] }, text: "Role customer can reach only support and billing." }]));
    await i18n.changeLanguage("de");
    renderWithProviders(<PolicySummarySection ctx={ctx()} />);

    const item = await screen.findByTestId("mail-control-policy-statement-roles.reachOnly");
    expect(item.textContent).toBe("Rolle customer erreicht nur support und billing.");
  });

  it("falls back to the backend's English text for a code this build does not know", async () => {
    serve(view([{ code: "sendOut.somethingNew", params: {}, text: "A sentence from a newer backend." }]));
    renderWithProviders(<PolicySummarySection ctx={ctx()} />);

    expect((await screen.findByTestId("mail-control-policy-statement-sendOut.somethingNew")).textContent).toBe("A sentence from a newer backend.");
  });

  it("reads again when the page moves to a new version, so a sibling section's save is reflected", async () => {
    const calls = serve((n) => view([{ code: "sendOut.off", params: {}, text: "No mail goes to third parties." }], n === 1 ? 4 : 5));
    const { rerender } = renderWithProviders(<PolicySummarySection ctx={ctx()} />);
    await screen.findByTestId("mail-control-policy");
    expect(calls()).toBe(1);

    rerender(<PolicySummarySection ctx={ctx({ version: 5 })} />);
    await waitFor(() => expect(calls()).toBe(2));
    await waitFor(() => expect(screen.getByTestId("mail-control-policy-version").textContent).toContain("5"));
  });

  it("says when the policy cannot be read, and reads again on request", async () => {
    const calls = serve(view([]), 500);
    renderWithProviders(<PolicySummarySection ctx={ctx()} />);

    await screen.findByTestId("mail-control-policy-error", undefined, { timeout: 5000 });
    const before = calls();
    await userEvent.setup().click(screen.getByTestId("mail-control-policy-retry"));
    await waitFor(() => expect(calls()).toBeGreaterThan(before));
  });

  it("has a key for every group and every statement code in English and German alike", () => {
    const enPolicy = en.mailControl.policy;
    const dePolicy = de.mailControl.policy;
    expect(Object.keys(dePolicy.statement)).toEqual(Object.keys(enPolicy.statement));
    for (const [group, codes] of Object.entries(enPolicy.statement)) {
      expect(Object.keys((dePolicy.statement as Record<string, object>)[group] ?? {})).toEqual(Object.keys(codes));
    }
  });
});
