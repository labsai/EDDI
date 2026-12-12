import { describe, it, expect, vi } from "vitest";
import { fireEvent, screen, waitFor } from "@testing-library/react";
import { http, HttpResponse } from "msw";
import { Toaster } from "sonner";
import { server } from "@eddi/app-kit/test/mocks/server";
import { renderWithProviders, userEvent } from "@eddi/app-kit/test/test-utils";
import { EmailSenderRolesEditor } from "@/components/channels/email-sender-roles";
import { parseRolesDocument } from "@/lib/email-roles";

function render(onChanged = vi.fn(), disabled = false) {
  renderWithProviders(
    <>
      <Toaster />
      <EmailSenderRolesEditor integrationId="mail1" disabled={disabled} onChanged={onChanged} />
    </>,
  );
  return onChanged;
}

describe("EmailSenderRolesEditor", () => {
  it("summarises the roles and warns what their trust rests on", async () => {
    render();
    await waitFor(() => expect(screen.getByTestId("email-roles-summary")).toBeInTheDocument());
    expect(screen.getByTestId("email-roles-summary").textContent).toContain("customer");
    expect(screen.getByTestId("email-roles-summary").textContent).toContain("kb_search");
    expect(screen.getByTestId("email-roles-trust")).toBeInTheDocument();
  });

  it("replaces the roles with the version it read and the reason, and reports the new version", async () => {
    let sent: Record<string, unknown> | undefined;
    server.use(
      http.put("*/channelstore/channels/:id/email-roles", async ({ request }) => {
        sent = (await request.json()) as Record<string, unknown>;
        return HttpResponse.json({ previousVersion: 1, version: 2, changed: true, senderRoles: [], rolePolicies: {}, changes: [], warnings: [] });
      }),
    );
    const onChanged = render();
    const user = userEvent.setup();
    await waitFor(() => expect(screen.getByTestId("email-roles-json")).toBeInTheDocument());

    fireEvent.change(screen.getByTestId("email-roles-json"), {
      target: { value: JSON.stringify({ senderRoles: [{ role: "exec", senders: ["cfo@x.com"] }], rolePolicies: { exec: {} } }) },
    });
    await user.type(screen.getByTestId("email-roles-reason"), "CFO");
    await user.click(screen.getByTestId("email-roles-apply"));

    await waitFor(() => expect(onChanged).toHaveBeenCalledWith(2));
    expect(sent).toMatchObject({ expectedVersion: 1, senderRoles: [{ role: "exec", senders: ["cfo@x.com"] }], reason: "CFO" });
  });

  it("sends the version the draft was started from, even when a refresh loads a newer one", async () => {
    let sent: Record<string, unknown> | undefined;
    server.use(
      http.put("*/channelstore/channels/:id/email-roles", async ({ request }) => {
        sent = (await request.json()) as Record<string, unknown>;
        return HttpResponse.json({ previousVersion: 1, version: 3, changed: true, senderRoles: [], rolePolicies: {}, changes: [], warnings: [] });
      }),
    );
    const { queryClient } = renderWithProviders(
      <>
        <Toaster />
        <EmailSenderRolesEditor integrationId="mail1" onChanged={vi.fn()} />
      </>,
    );
    const user = userEvent.setup();
    await waitFor(() => expect(screen.getByTestId("email-roles-json")).toBeInTheDocument());
    fireEvent.change(screen.getByTestId("email-roles-json"), {
      target: { value: JSON.stringify({ senderRoles: [{ role: "exec", senders: ["cfo@x.com"] }], rolePolicies: { exec: {} } }) },
    });
    // Another admin saved version 2 meanwhile, and a refresh loaded it.
    server.use(
      http.get("*/channelstore/channels/:id/email-roles", () => HttpResponse.json({ version: 2, senderRoles: [], rolePolicies: {} })),
    );
    await queryClient.invalidateQueries();
    await user.click(screen.getByTestId("email-roles-apply"));

    await waitFor(() => expect(sent).toBeDefined());
    expect(sent).toMatchObject({ expectedVersion: 1 });
  });

  it("does not apply text that is not a roles document", async () => {
    render();
    await waitFor(() => expect(screen.getByTestId("email-roles-json")).toBeInTheDocument());
    fireEvent.change(screen.getByTestId("email-roles-json"), { target: { value: "[1, 2" } });
    expect(screen.getByTestId("email-roles-invalid")).toBeInTheDocument();
    expect(screen.getByTestId("email-roles-apply")).toBeDisabled();
  });

  it("is not applied while the page has unsaved changes", async () => {
    render(vi.fn(), true);
    await waitFor(() => expect(screen.getByTestId("email-roles-disabled")).toBeInTheDocument());
    expect(screen.getByTestId("email-roles-json")).toBeDisabled();
  });

  it("shows a viewer the summary only, without the editor", async () => {
    renderWithProviders(<EmailSenderRolesEditor integrationId="mail1" canEdit={false} onChanged={vi.fn()} />);
    await waitFor(() => expect(screen.getByTestId("email-roles-summary")).toBeInTheDocument());
    expect(screen.queryByTestId("email-roles-json")).not.toBeInTheDocument();
  });

  it("treats a lone anonymous policy as active roles, not as none", async () => {
    server.use(
      http.get("*/channelstore/channels/:id/email-roles", () =>
        HttpResponse.json({ version: 1, senderRoles: [], rolePolicies: { anonymous: { targets: ["support"] } } }),
      ),
    );
    render();
    await waitFor(() => expect(screen.getByTestId("email-roles-summary")).toBeInTheDocument());
    expect(screen.queryByTestId("email-roles-none")).not.toBeInTheDocument();
    expect(screen.getByTestId("email-roles-summary").textContent).toContain("anonymous");
  });

  it("shows a role without a policy as blocked, not as reaching every target", async () => {
    server.use(
      http.get("*/channelstore/channels/:id/email-roles", () =>
        HttpResponse.json({ version: 1, senderRoles: [{ role: "exec", senders: ["cfo@x.com"] }], rolePolicies: {} }),
      ),
    );
    render();
    await waitFor(() => expect(screen.getByTestId("email-role-blocked-exec")).toBeInTheDocument());
    expect(screen.getByTestId("email-role-blocked-exec").textContent).toContain("blocked");
    expect(screen.getByTestId("email-roles-summary").textContent).not.toContain("targets: *");
  });

  it("reports unapplied role edits to the page, and clears the report when the editor goes", async () => {
    const onUnapplied = vi.fn();
    const { unmount } = renderWithProviders(<EmailSenderRolesEditor integrationId="mail1" onChanged={vi.fn()} onUnappliedChange={onUnapplied} />);
    await waitFor(() => expect(screen.getByTestId("email-roles-json")).toBeInTheDocument());
    fireEvent.change(screen.getByTestId("email-roles-json"), {
      target: { value: JSON.stringify({ senderRoles: [{ role: "exec", senders: ["cfo@x.com"] }], rolePolicies: { exec: {} } }) },
    });
    await waitFor(() => expect(onUnapplied).toHaveBeenLastCalledWith(true));
    unmount();
    expect(onUnapplied).toHaveBeenLastCalledWith(false);
  });

  it("parses only an object of roles and policies", () => {
    expect(parseRolesDocument("{}")).toEqual({ senderRoles: [], rolePolicies: {} });
    expect(parseRolesDocument("[]")).toBeNull();
    expect(parseRolesDocument('{"senderRoles": {}}')).toBeNull();
    // a misspelled key must not become a valid empty replacement
    expect(parseRolesDocument('{"senderRoles":[],"rolePolices":{"default":{"tools":[]}}}')).toBeNull();
  });
});
