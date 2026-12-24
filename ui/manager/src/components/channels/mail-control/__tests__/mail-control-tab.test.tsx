import { useState } from "react";
import { describe, it, expect, vi } from "vitest";
import { fireEvent, screen, waitFor, within } from "@testing-library/react";
import { http, HttpResponse } from "msw";
import { Toaster } from "sonner";
import { Bug } from "lucide-react";
import { server } from "@eddi/app-kit/test/mocks/server";
import { renderWithProviders, userEvent } from "@eddi/app-kit/test/test-utils";
import { MailControlTab } from "@/components/channels/mail-control/mail-control-tab";
import { MAIL_CONTROL_SECTIONS } from "@/components/channels/mail-control/sections";
import type { MailControlAccess, MailControlContext, MailControlSection } from "@/components/channels/mail-control/types";
import type { ChannelIntegrationConfiguration } from "@/lib/api/channels";

const STORED: ChannelIntegrationConfiguration = {
  name: "Support mailbox",
  channelType: "email",
  platformConfig: {
    mode: "trigger",
    transport: "imap",
    connection: "support-mailbox",
    host: "imap.example.com",
    address: "support@example.com",
    senderAllowlist: "bob@partner.com",
    maxTurnsPerSenderPerDay: "50",
  },
  targets: [
    { name: "support", type: "AGENT", targetId: "agent1", triggers: [], observeMode: false, observeConfig: null, approvalPolicy: "actions" },
    { name: "team", type: "GROUP", targetId: "group1", triggers: ["team"], observeMode: false, observeConfig: null },
  ],
  defaultTargetName: "support",
  emailControl: { senderRoles: [{ role: "customer", senders: ["*@customer-a.com"] }], rolePolicies: { customer: { targets: ["support"] } } },
};

const EDITOR: MailControlAccess = { canView: true, canEdit: true, isApprover: false };
const VIEWER: MailControlAccess = { canView: true, canEdit: false, isApprover: false };

function renderTab(overrides: Partial<MailControlContext> = {}, sections?: readonly MailControlSection[]) {
  const onChanged = vi.fn();
  const ctx: MailControlContext = {
    integrationId: "mail1",
    config: STORED,
    version: 4,
    access: EDITOR,
    disabled: false,
    onChanged,
    ...overrides,
  };
  renderWithProviders(
    <>
      <Toaster />
      <MailControlTab ctx={ctx} sections={sections} />
    </>,
  );
  return onChanged;
}

/** Captures the whole-document saves (`PUT /channelstore/channels/{id}?version=N`). */
function captureWholeSaves(status = 200) {
  const saves: { version: string | null; body: ChannelIntegrationConfiguration }[] = [];
  server.use(
    http.put("*/channelstore/channels/:id", async ({ request }) => {
      saves.push({ version: new URL(request.url).searchParams.get("version"), body: (await request.json()) as ChannelIntegrationConfiguration });
      if (status === 409) return HttpResponse.json({ message: "conflict" }, { status: 409 });
      return new HttpResponse(null, { status: 200, headers: { Location: "eddi://ai.labs.channel/channelstore/channels/mail1?version=5" } });
    }),
  );
  return saves;
}

describe("MailControlTab — the extension point", () => {
  it("renders a section registered next to the built ones, and leaves out one that is not visible", () => {
    const extra: MailControlSection = {
      id: "heldMail",
      title: ["mailControl.test.title", "Held mail"],
      description: ["mailControl.test.description", "Mail kept for review."],
      icon: Bug,
      rest: { read: "GET /channelstore/channels/{id}/email-held" },
      mcp: { read: ["list_held_email"] },
      Component: ({ ctx }) => <p data-testid="held-mail-body">{ctx.integrationId}@{ctx.version}</p>,
    };
    const hidden: MailControlSection = { ...extra, id: "hidden", visible: () => false };
    renderTab({}, [extra, hidden]);
    expect(screen.getByTestId("mail-control-section-heldMail")).toBeInTheDocument();
    expect(screen.getByTestId("held-mail-body").textContent).toBe("mail1@4");
    expect(screen.queryByTestId("mail-control-section-hidden")).not.toBeInTheDocument();
  });

  it("names a REST endpoint and an MCP read tool for every section, and an MCP write tool for every one that writes", () => {
    for (const section of MAIL_CONTROL_SECTIONS) {
      expect(section.rest.read, section.id).toMatch(/^GET \//);
      expect(section.mcp.read.length, section.id).toBeGreaterThan(0);
      if (section.rest.write) expect(section.mcp.write?.length ?? 0, section.id).toBeGreaterThan(0);
    }
    expect(MAIL_CONTROL_SECTIONS.map((s) => s.id)).toEqual(["policy", "senders", "roles", "approval", "sendOut", "gate", "waiting"]);
  });
});

describe("MailControlTab — access", () => {
  it("shows a view-only user every section's values without a single control to change them", async () => {
    renderTab({ access: VIEWER });
    expect(screen.getByTestId("mail-control-view-only")).toBeInTheDocument();
    await waitFor(() => expect(screen.getAllByTestId("email-sender-chip-allow")).toHaveLength(1));
    // Sender lists: no add field, no remove button.
    expect(screen.queryByTestId("email-senders-allow-input")).not.toBeInTheDocument();
    expect(within(screen.getByTestId("email-sender-lists")).queryAllByRole("button")).toHaveLength(0);
    // Roles and send-out: the summaries only.
    await waitFor(() => expect(screen.getByTestId("email-roles-summary")).toBeInTheDocument());
    expect(screen.queryByTestId("email-roles-json")).not.toBeInTheDocument();
    await waitFor(() => expect(screen.getByTestId("email-send-out-summary")).toBeInTheDocument());
    expect(screen.queryByTestId("email-send-out-recipients")).not.toBeInTheDocument();
    // Approval gate and gate settings: shown, disabled.
    expect(screen.getByTestId("target-approval-policy-0")).toBeDisabled();
    expect(screen.getByTestId("target-send-out-0")).toBeDisabled();
    expect(screen.queryByTestId("target-readonly-input-0")).not.toBeInTheDocument();
    expect(screen.getByTestId("mail-control-gate-max-turns")).toBeDisabled();
    expect(screen.getByTestId("mail-control-gate-require-auth")).toBeDisabled();
    expect(screen.queryByTestId("mail-control-approval-apply")).not.toBeInTheDocument();
    expect(screen.queryByTestId("mail-control-gate-apply")).not.toBeInTheDocument();
  });

  it("shows the waiting-for-a-human section to approvers only", () => {
    renderTab({ access: EDITOR });
    expect(screen.queryByTestId("mail-control-section-waiting")).not.toBeInTheDocument();
  });

  it("points an approver at the approvals page, the one queue", () => {
    renderTab({ access: { ...VIEWER, isApprover: true } });
    expect(screen.getByTestId("mail-control-waiting-link")).toHaveAttribute("href", "/manage/approvals");
  });

  it("says when the page is on an older version than the current one, and moves to the current one on request", async () => {
    server.use(http.get("*/channelstore/channels/:id/currentversion", () => HttpResponse.json(6)));
    const onChanged = renderTab({ access: VIEWER });
    const user = userEvent.setup();
    expect(await screen.findByTestId("mail-control-stale")).toHaveTextContent("version 4");
    await user.click(screen.getByTestId("mail-control-stale-open"));
    expect(onChanged).toHaveBeenCalledWith(6);
  });

  it("says nothing about versions when the page is on the current one", async () => {
    server.use(http.get("*/channelstore/channels/:id/currentversion", () => HttpResponse.json(4)));
    renderTab();
    await waitFor(() => expect(screen.getByTestId("email-senders-allow-input")).toBeInTheDocument());
    expect(screen.queryByTestId("mail-control-stale")).not.toBeInTheDocument();
  });

  it("applies nothing while the Settings view holds unsaved changes", async () => {
    renderTab({ disabled: true });
    expect(screen.getByTestId("mail-control-save-first")).toBeInTheDocument();
    await waitFor(() => expect(screen.getByTestId("email-senders-allow-input")).toBeDisabled());
    expect(screen.getByTestId("target-approval-policy-0")).toBeDisabled();
    expect(screen.getByTestId("mail-control-gate-max-turns")).toBeDisabled();
  });
});

describe("MailControlTab — each section saves through its own endpoint", () => {
  it("sender lists: POST .../email-senders with the version the lists were read at", async () => {
    let sent: Record<string, unknown> | undefined;
    server.use(
      http.post("*/channelstore/channels/:id/email-senders", async ({ request }) => {
        sent = (await request.json()) as Record<string, unknown>;
        return HttpResponse.json({ previousVersion: 1, version: 2, changed: true, allow: [], block: [], added: [], removed: [], unchanged: [], warnings: [] });
      }),
    );
    const onChanged = renderTab();
    const user = userEvent.setup();
    await user.type(await screen.findByTestId("email-senders-allow-input"), "alice@partner.com{Enter}");
    await user.click(screen.getByTestId("email-senders-apply"));
    await waitFor(() => expect(onChanged).toHaveBeenCalledWith(2));
    expect(sent).toMatchObject({ expectedVersion: 1, add: { allow: ["alice@partner.com"] } });
  });

  it("sender roles: PUT .../email-roles with the version the roles were read at", async () => {
    let sent: Record<string, unknown> | undefined;
    server.use(
      http.put("*/channelstore/channels/:id/email-roles", async ({ request }) => {
        sent = (await request.json()) as Record<string, unknown>;
        return HttpResponse.json({ previousVersion: 1, version: 2, changed: true, senderRoles: [], rolePolicies: {}, changes: ["x"], warnings: [] });
      }),
    );
    const onChanged = renderTab();
    const user = userEvent.setup();
    const json = await screen.findByTestId("email-roles-json");
    fireEvent.change(json, { target: { value: JSON.stringify({ senderRoles: [], rolePolicies: {} }) } });
    await user.click(screen.getByTestId("email-roles-apply"));
    await waitFor(() => expect(onChanged).toHaveBeenCalledWith(2));
    expect(sent).toMatchObject({ expectedVersion: 1, senderRoles: [], rolePolicies: {} });
  });

  it("send-out: PUT .../email-send-out with the version the settings were read at", async () => {
    let sent: Record<string, unknown> | undefined;
    server.use(
      http.put("*/channelstore/channels/:id/email-send-out", async ({ request }) => {
        sent = (await request.json()) as Record<string, unknown>;
        return HttpResponse.json({ previousVersion: 1, version: 2, changed: true, sendOut: null, internalDomains: [], changes: [], warnings: [] });
      }),
    );
    const onChanged = renderTab();
    const user = userEvent.setup();
    fireEvent.change(await screen.findByTestId("email-send-out-domains"), { target: { value: "contoso.com\nfabrikam.com" } });
    await user.click(screen.getByTestId("email-send-out-apply"));
    await waitFor(() => expect(onChanged).toHaveBeenCalledWith(2));
    expect(sent).toMatchObject({ expectedVersion: 1, internalDomains: ["contoso.com", "fabrikam.com"] });
  });

  it("approval gate: the stored document at the version it read, with only the targets' gate changed", async () => {
    const saves = captureWholeSaves();
    const onChanged = renderTab();
    const user = userEvent.setup();
    await user.selectOptions(screen.getByTestId("target-approval-policy-0"), "everyTurn");
    await user.click(screen.getByTestId("mail-control-approval-apply"));
    await waitFor(() => expect(onChanged).toHaveBeenCalledWith(5));
    expect(saves).toHaveLength(1);
    expect(saves[0]!.version).toBe("4");
    expect(saves[0]!.body.targets[0]!.approvalPolicy).toBe("everyTurn");
    expect(saves[0]!.body.targets[1]).toEqual(STORED.targets[1]);
    // The roles and the sender lists go back exactly as stored.
    expect(saves[0]!.body.emailControl).toEqual(STORED.emailControl);
    expect(saves[0]!.body.platformConfig.senderAllowlist).toBe("bob@partner.com");
  });

  it("gate settings: the stored document at the version it read, with only the gate keys changed", async () => {
    const saves = captureWholeSaves();
    const onChanged = renderTab();
    const user = userEvent.setup();
    const turns = screen.getByTestId("mail-control-gate-max-turns");
    await user.clear(turns);
    await user.type(turns, "10");
    await user.click(screen.getByTestId("mail-control-gate-apply"));
    await waitFor(() => expect(onChanged).toHaveBeenCalledWith(5));
    expect(saves[0]!.version).toBe("4");
    expect(saves[0]!.body.platformConfig).toEqual({ ...STORED.platformConfig, maxTurnsPerSenderPerDay: "10" });
    expect(saves[0]!.body.targets).toEqual(STORED.targets);
    expect(saves[0]!.body.emailControl).toEqual(STORED.emailControl);
  });

  it("gate settings: requireAuthentication the backend reads as off, in other spelling, leaves the box unticked", () => {
    renderTab({ config: { ...STORED, platformConfig: { ...STORED.platformConfig, requireAuthentication: " FALSE " } } });
    expect(screen.getByTestId("mail-control-gate-require-auth")).not.toBeChecked();
    expect(screen.queryByTestId("mail-control-gate-apply")).not.toBeInTheDocument();
  });

  it("gate settings: a thread-participants mode in other spelling selects the option it means", () => {
    renderTab({
      config: { ...STORED, platformConfig: { ...STORED.platformConfig, mode: "conversation", threadParticipants: " ANYAUTHENTICATEDPARTICIPANT " } },
    });
    expect((screen.getByTestId("mail-control-gate-participants") as HTMLSelectElement).value).toBe("anyAuthenticatedParticipant");
    expect(screen.queryByTestId("mail-control-gate-apply")).not.toBeInTheDocument();
  });

  it("gate settings: an invalid cap is refused before anything is sent", async () => {
    const saves = captureWholeSaves();
    renderTab();
    const user = userEvent.setup();
    const turns = screen.getByTestId("mail-control-gate-max-turns");
    await user.clear(turns);
    await user.type(turns, "lots");
    await user.click(screen.getByTestId("mail-control-gate-apply"));
    expect(await screen.findByText("The daily turn limit must be a whole number from 0 to 100000.")).toBeInTheDocument();
    expect(saves).toHaveLength(0);
  });

  it("gate settings: a box ticked off and on again changes nothing, so nothing is offered to apply", async () => {
    renderTab();
    const user = userEvent.setup();
    const box = screen.getByTestId("mail-control-gate-require-auth");
    await user.click(box);
    expect(screen.getByTestId("mail-control-gate-apply")).toBeInTheDocument();
    await user.click(box);
    expect(screen.queryByTestId("mail-control-gate-apply")).not.toBeInTheDocument();
  });

  it("gate settings: a refusal of a redacted document says what to do instead of the raw 400", async () => {
    server.use(
      http.put("*/channelstore/channels/:id", () =>
        HttpResponse.json(
          { message: "The document contains the redaction marker ('<redacted') at platformConfig.x. It was read through a redacted view." },
          { status: 400 },
        ),
      ),
    );
    renderTab();
    const user = userEvent.setup();
    await user.type(screen.getByTestId("mail-control-gate-budget"), "3");
    await user.click(screen.getByTestId("mail-control-gate-apply"));
    expect(await screen.findByText(/holds a credential you cannot see/)).toBeInTheDocument();
    // The edit stays, to apply once an administrator has fixed the credential.
    expect(screen.getByTestId("mail-control-gate-budget")).toHaveValue("3");
  });
});

/** A page stand-in: moves to the version a section names, with what that version stores. */
function VersionedTab({ versions, onChanged }: { versions: Record<number, ChannelIntegrationConfiguration>; onChanged: (v: number) => void }) {
  const [version, setVersion] = useState(4);
  return (
    <MailControlTab
      ctx={{
        integrationId: "mail1",
        config: versions[version] ?? STORED,
        version,
        access: EDITOR,
        disabled: false,
        onChanged: (v) => {
          onChanged(v);
          setVersion(v);
        },
      }}
    />
  );
}

function renderVersioned(versions: Record<number, ChannelIntegrationConfiguration>) {
  const onChanged = vi.fn();
  renderWithProviders(
    <>
      <Toaster />
      <VersionedTab versions={versions} onChanged={onChanged} />
    </>,
  );
  return onChanged;
}

describe("MailControlTab — one section's save and the others' edits", () => {
  it("keeps another section's unapplied edit when a save moves the page to a new version", async () => {
    captureWholeSaves();
    const v5 = { ...STORED, targets: [{ ...STORED.targets[0]!, approvalPolicy: "everyTurn" as const }, STORED.targets[1]!] };
    const onChanged = renderVersioned({ 4: STORED, 5: v5 });
    const user = userEvent.setup();
    const turns = screen.getByTestId("mail-control-gate-max-turns");
    await user.clear(turns);
    await user.type(turns, "10");
    await user.selectOptions(screen.getByTestId("target-approval-policy-0"), "everyTurn");
    await user.click(screen.getByTestId("mail-control-approval-apply"));
    await waitFor(() => expect(onChanged).toHaveBeenCalledWith(5));
    // Version 5 is on the page; the gate edit is still there, still to apply.
    expect(screen.getByTestId("mail-control-gate-max-turns")).toHaveValue("10");
    expect(screen.getByTestId("mail-control-gate-apply")).toBeEnabled();
  });

  it("disables the other sections while one is being applied", async () => {
    let release: () => void = () => {};
    server.use(
      http.put("*/channelstore/channels/:id", async () => {
        await new Promise<void>((resolve) => (release = resolve));
        return new HttpResponse(null, { status: 200, headers: { Location: "eddi://ai.labs.channel/channelstore/channels/mail1?version=5" } });
      }),
    );
    renderTab();
    const user = userEvent.setup();
    await screen.findByTestId("email-senders-allow-input");
    await user.selectOptions(screen.getByTestId("target-approval-policy-0"), "everyTurn");
    await user.click(screen.getByTestId("mail-control-approval-apply"));
    await waitFor(() => expect(screen.getByTestId("mail-control-gate-max-turns")).toBeDisabled());
    expect(screen.getByTestId("email-senders-allow-input")).toBeDisabled();
    // A Discard now would be undone when the save returns.
    expect(screen.getByTestId("mail-control-approval-discard")).toBeDisabled();
    for (const notice of ["mail-control-save-first", "email-senders-disabled", "email-roles-disabled", "email-send-out-disabled"]) {
      expect(screen.queryByTestId(notice)).toBeNull();
    }
    release();
    await waitFor(() => expect(screen.getByTestId("mail-control-gate-max-turns")).toBeEnabled());
  });

  it("reports an unapplied edit in any section, and its end", async () => {
    const onDirtyChange = vi.fn();
    renderTab({ onDirtyChange });
    const user = userEvent.setup();
    await user.type(screen.getByTestId("mail-control-gate-budget"), "3");
    await waitFor(() => expect(onDirtyChange).toHaveBeenLastCalledWith(true, true));
    await user.click(screen.getByTestId("mail-control-gate-discard"));
    await waitFor(() => expect(onDirtyChange).toHaveBeenLastCalledWith(false, false));
    await user.type(await screen.findByTestId("email-senders-allow-input"), "alice@partner.com{Enter}");
    await waitFor(() => expect(onDirtyChange).toHaveBeenLastCalledWith(true, true));
  });
});

describe("MailControlTab — unknown access", () => {
  it("says it is checking while the access is not in yet", () => {
    renderTab({ access: { canView: false, canEdit: false, isApprover: false }, accessState: "loading" });
    expect(screen.getByTestId("mail-control-access-loading")).toBeInTheDocument();
    expect(screen.queryByTestId("mail-control-section-senders")).not.toBeInTheDocument();
  });

  it("says the access could not be determined, and asks again on Retry", async () => {
    const onRetryAccess = vi.fn();
    renderTab({ access: { canView: false, canEdit: false, isApprover: false }, accessState: "unknown", onRetryAccess });
    await userEvent.setup().click(screen.getByTestId("mail-control-access-retry"));
    expect(onRetryAccess).toHaveBeenCalledTimes(1);
  });

  it("leaves no label pointing at a control a viewer is not offered", async () => {
    const { container } = renderWithProviders(<MailControlTab ctx={{ integrationId: "mail1", config: STORED, version: 4, access: VIEWER, disabled: false, onChanged: vi.fn() }} />);
    await waitFor(() => expect(screen.getByTestId("email-send-out-summary")).toBeInTheDocument());
    for (const label of Array.from(container.querySelectorAll("label[for]"))) {
      expect(document.getElementById(label.getAttribute("for")!), label.textContent ?? "").not.toBeNull();
    }
  });
});

describe("MailControlTab — a 409 conflict", () => {
  it("approval gate: moves to the current version and re-applies the user's change to it, ready to apply again", async () => {
    let status = 409;
    const saves: { version: string | null; body: ChannelIntegrationConfiguration }[] = [];
    server.use(
      http.put("*/channelstore/channels/:id", async ({ request }) => {
        saves.push({ version: new URL(request.url).searchParams.get("version"), body: (await request.json()) as ChannelIntegrationConfiguration });
        if (status === 409) return HttpResponse.json({ message: "conflict" }, { status: 409 });
        return new HttpResponse(null, { status: 200, headers: { Location: "eddi://ai.labs.channel/channelstore/channels/mail1?version=8" } });
      }),
      http.get("*/channelstore/channels/:id/currentversion", () => HttpResponse.json(7)),
    );
    // Someone else gave the target a read-only tool and capped the turns meanwhile.
    const v7: ChannelIntegrationConfiguration = {
      ...STORED,
      platformConfig: { ...STORED.platformConfig, maxTurnsPerSenderPerDay: "20" },
      targets: [{ ...STORED.targets[0]!, readOnlyTools: ["lookup_order"] }, STORED.targets[1]!],
    };
    const onChanged = renderVersioned({ 4: STORED, 7: v7 });
    const user = userEvent.setup();
    await user.selectOptions(screen.getByTestId("target-approval-policy-0"), "firstContact");
    await user.click(screen.getByTestId("mail-control-approval-apply"));
    await waitFor(() => expect(onChanged).toHaveBeenCalledWith(7));
    expect(await screen.findByText(/Someone changed this integration meanwhile/)).toBeInTheDocument();
    // The user's change on top of what version 7 stores.
    expect(screen.getByTestId("target-approval-policy-0")).toHaveValue("firstContact");
    expect(screen.getByText("lookup_order")).toBeInTheDocument();
    const apply = screen.getByTestId("mail-control-approval-apply");
    expect(apply).toBeEnabled();
    status = 200;
    await user.click(apply);
    await waitFor(() => expect(saves).toHaveLength(2));
    expect(saves[1]!.version).toBe("7");
    expect(saves[1]!.body.targets[0]).toMatchObject({ approvalPolicy: "firstContact", readOnlyTools: ["lookup_order"] });
    expect(saves[1]!.body.platformConfig.maxTurnsPerSenderPerDay).toBe("20");
  });

  it("approval gate: an edit whose target got another agent stays unresolved, and is never put on that agent", async () => {
    captureWholeSaves(409);
    server.use(http.get("*/channelstore/channels/:id/currentversion", () => HttpResponse.json(7)));
    const v7: ChannelIntegrationConfiguration = { ...STORED, targets: [{ ...STORED.targets[0]!, targetId: "agent9" }, STORED.targets[1]!] };
    const onChanged = renderVersioned({ 4: STORED, 7: v7, 5: { ...v7, targets: [{ ...v7.targets[0]!, approvalPolicy: "firstContact" }, v7.targets[1]!] } });
    const user = userEvent.setup();
    await user.selectOptions(screen.getByTestId("target-approval-policy-0"), "everyTurn");
    await user.click(screen.getByTestId("mail-control-approval-apply"));
    await waitFor(() => expect(onChanged).toHaveBeenCalledWith(7));
    expect(await screen.findByTestId("mail-control-approval-unmatched")).toHaveTextContent("support");
    expect(screen.getByTestId("target-approval-policy-0")).toHaveValue("actions");
    expect(screen.getByTestId("mail-control-approval-apply")).toBeDisabled();
    expect(screen.getByTestId("mail-control-approval-unmatched")).toHaveTextContent("support – Approval before acting");
    // Applying another field does not settle it.
    const saves = captureWholeSaves();
    await user.click(screen.getByTestId("target-send-out-0"));
    await user.click(screen.getByTestId("mail-control-approval-apply"));
    await waitFor(() => expect(onChanged).toHaveBeenCalledWith(5));
    expect(saves.map((save) => save.version)).toEqual(["7"]);
    expect(saves[0]!.body.targets[0]).toMatchObject({ name: "support", targetId: "agent9", approvalPolicy: "actions", sendOutTarget: true });
    expect(await screen.findByTestId("mail-control-approval-unmatched")).toHaveTextContent("support");
    await user.click(screen.getByTestId("mail-control-approval-discard"));
    expect(screen.queryByTestId("mail-control-approval-unmatched")).toBeNull();
  });

  it.each([
    ["another agent", { targetId: "agent9" }],
    ["another name", { name: "helpdesk" }],
  ])("approval gate: setting the field again on the target that got %s settles the edit", async (_, change) => {
    captureWholeSaves(409);
    server.use(http.get("*/channelstore/channels/:id/currentversion", () => HttpResponse.json(7)));
    const moved = { ...STORED.targets[0]!, ...change };
    const v7: ChannelIntegrationConfiguration = { ...STORED, defaultTargetName: moved.name, targets: [moved, STORED.targets[1]!] };
    const onChanged = renderVersioned({ 4: STORED, 7: v7, 5: { ...v7, targets: [{ ...moved, approvalPolicy: "firstContact" }, STORED.targets[1]!] } });
    const user = userEvent.setup();
    await user.selectOptions(screen.getByTestId("target-approval-policy-0"), "everyTurn");
    await user.click(screen.getByTestId("mail-control-approval-apply"));
    await waitFor(() => expect(onChanged).toHaveBeenCalledWith(7));
    expect(await screen.findByTestId("mail-control-approval-unmatched")).toBeInTheDocument();
    const saves = captureWholeSaves();
    await user.selectOptions(screen.getByTestId("target-approval-policy-0"), "firstContact");
    await user.click(screen.getByTestId("mail-control-approval-apply"));
    await waitFor(() => expect(onChanged).toHaveBeenCalledWith(5));
    expect(saves.map((save) => save.version)).toEqual(["7"]);
    expect(saves[0]!.body.targets[0]).toMatchObject({ name: moved.name, targetId: moved.targetId, approvalPolicy: "firstContact" });
    await waitFor(() => expect(screen.queryByTestId("mail-control-approval-unmatched")).toBeNull());
    expect(screen.queryByTestId("mail-control-approval-apply")).toBeNull();
  });

  it("approval gate: settles nothing when two targets could be the one that was edited", async () => {
    captureWholeSaves(409);
    server.use(http.get("*/channelstore/channels/:id/currentversion", () => HttpResponse.json(7)));
    const support = STORED.targets[0]!;
    // Renamed to helpdesk, and its old name given to another agent.
    const targets = [{ ...support, targetId: "agent2" }, { ...support, name: "helpdesk" }];
    const v7: ChannelIntegrationConfiguration = { ...STORED, targets };
    const onChanged = renderVersioned({ 4: STORED, 7: v7, 5: { ...v7, targets: [{ ...targets[0]!, approvalPolicy: "firstContact" }, targets[1]!] } });
    const user = userEvent.setup();
    await user.selectOptions(screen.getByTestId("target-approval-policy-0"), "everyTurn");
    await user.click(screen.getByTestId("mail-control-approval-apply"));
    await waitFor(() => expect(onChanged).toHaveBeenCalledWith(7));
    expect(await screen.findByTestId("mail-control-approval-unmatched")).toBeInTheDocument();
    const saves = captureWholeSaves();
    await user.selectOptions(screen.getByTestId("target-approval-policy-0"), "firstContact");
    await user.click(screen.getByTestId("mail-control-approval-apply"));
    await waitFor(() => expect(onChanged).toHaveBeenCalledWith(5));
    expect(saves.map((save) => save.version)).toEqual(["7"]);
    expect(saves[0]!.body.targets).toMatchObject([{ name: "support", targetId: "agent2", approvalPolicy: "firstContact" }, { name: "helpdesk", targetId: "agent1", approvalPolicy: "actions" }]);
    expect(await screen.findByTestId("mail-control-approval-unmatched")).toHaveTextContent("support");
  });

  it("approval gate: an edit on another target of the same agent does not settle the one that was removed", async () => {
    captureWholeSaves(409);
    server.use(http.get("*/channelstore/channels/:id/currentversion", () => HttpResponse.json(7)));
    const other = { ...STORED.targets[0]!, name: "billing" };
    const v4: ChannelIntegrationConfiguration = { ...STORED, defaultTargetName: "billing", targets: [STORED.targets[0]!, other] };
    const v7: ChannelIntegrationConfiguration = { ...v4, targets: [other] };
    const onChanged = renderVersioned({ 4: v4, 7: v7, 5: { ...v7, targets: [{ ...other, approvalPolicy: "firstContact" }] } });
    const user = userEvent.setup();
    await user.selectOptions(screen.getByTestId("target-approval-policy-0"), "everyTurn");
    await user.click(screen.getByTestId("mail-control-approval-apply"));
    await waitFor(() => expect(onChanged).toHaveBeenCalledWith(7));
    expect(await screen.findByTestId("mail-control-approval-unmatched")).toBeInTheDocument();
    const saves = captureWholeSaves();
    await user.selectOptions(screen.getByTestId("target-approval-policy-0"), "firstContact");
    await user.click(screen.getByTestId("mail-control-approval-apply"));
    await waitFor(() => expect(onChanged).toHaveBeenCalledWith(5));
    expect(saves.map((save) => save.version)).toEqual(["7"]);
    expect(saves[0]!.body.targets).toMatchObject([{ name: "billing", targetId: "agent1", approvalPolicy: "firstContact" }]);
    expect(await screen.findByTestId("mail-control-approval-unmatched")).toHaveTextContent("support");
  });

  it("gate settings: re-applies only the keys the user changed to the current version", async () => {
    captureWholeSaves(409);
    server.use(http.get("*/channelstore/channels/:id/currentversion", () => HttpResponse.json(9)));
    const v9: ChannelIntegrationConfiguration = { ...STORED, platformConfig: { ...STORED.platformConfig, maxTurnsPerSenderPerDay: "20" } };
    const onChanged = renderVersioned({ 4: STORED, 9: v9 });
    const user = userEvent.setup();
    await user.type(screen.getByTestId("mail-control-gate-budget"), "3");
    await user.click(screen.getByTestId("mail-control-gate-apply"));
    await waitFor(() => expect(onChanged).toHaveBeenCalledWith(9));
    await waitFor(() => expect(screen.getByTestId("mail-control-gate-max-turns")).toHaveValue("20"));
    expect(screen.getByTestId("mail-control-gate-budget")).toHaveValue("3");
    expect(screen.getByTestId("mail-control-gate-apply")).toBeEnabled();
  });

  it("keeps the edit when the version that answered 409 is still the current one", async () => {
    captureWholeSaves(409);
    server.use(http.get("*/channelstore/channels/:id/currentversion", () => HttpResponse.json(4)));
    const onChanged = renderTab();
    const user = userEvent.setup();
    await user.selectOptions(screen.getByTestId("target-approval-policy-0"), "everyTurn");
    await user.click(screen.getByTestId("mail-control-approval-apply"));
    await waitFor(() => expect(onChanged).toHaveBeenCalledWith(4));
    expect(screen.getByTestId("target-approval-policy-0")).toHaveValue("everyTurn");
    await waitFor(() => expect(screen.getByTestId("mail-control-approval-apply")).toBeEnabled());
  });

  it("sender lists: says so, reloads the lists and keeps the queued entries", async () => {
    server.use(
      http.post("*/channelstore/channels/:id/email-senders", () =>
        HttpResponse.json({ version: 3, allow: ["bob@partner.com"], block: [] }, { status: 409 }),
      ),
    );
    const onChanged = renderTab();
    const user = userEvent.setup();
    await user.type(await screen.findByTestId("email-senders-allow-input"), "alice@partner.com{Enter}");
    await user.click(screen.getByTestId("email-senders-apply"));
    expect(await screen.findByText(/The lists were reloaded/)).toBeInTheDocument();
    expect(onChanged).not.toHaveBeenCalled();
    expect(screen.getByText("alice@partner.com")).toBeInTheDocument();
    expect(screen.getByTestId("email-senders-apply")).toBeEnabled();
  });
});
