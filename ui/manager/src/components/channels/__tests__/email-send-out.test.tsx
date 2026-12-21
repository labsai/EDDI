import { describe, it, expect, vi } from "vitest";
import { fireEvent, screen, waitFor } from "@testing-library/react";
import { http, HttpResponse } from "msw";
import { Toaster } from "sonner";
import { server } from "@eddi/app-kit/test/mocks/server";
import { renderWithProviders, userEvent } from "@eddi/app-kit/test/test-utils";
import { EmailSendOutEditor } from "@/components/channels/email-send-out";
import { splitEntries } from "@/lib/email-send-out";

function render(onChanged = vi.fn(), disabled = false) {
  renderWithProviders(
    <>
      <Toaster />
      <EmailSendOutEditor integrationId="mail1" disabled={disabled} onChanged={onChanged} />
    </>,
  );
  return onChanged;
}

describe("EmailSendOutEditor", () => {
  it("summarises the send-out settings", async () => {
    render();
    await waitFor(() => expect(screen.getByTestId("email-send-out-summary")).toBeInTheDocument());
    expect(screen.getByTestId("email-send-out-summary").textContent).toContain("1");
    expect(screen.getByTestId("email-send-out-recipients")).toHaveValue("jane@customer-a.com");
    expect(screen.getByTestId("email-send-out-domains")).toHaveValue("contoso.com");
  });

  it("replaces the settings with the version it read, approveExternal fixed at every, and reports the new version", async () => {
    let sent: Record<string, unknown> | undefined;
    server.use(
      http.put("*/channelstore/channels/:id/email-send-out", async ({ request }) => {
        sent = (await request.json()) as Record<string, unknown>;
        return HttpResponse.json({ previousVersion: 1, version: 2, changed: true, sendOut: null, internalDomains: [], changes: [], warnings: [] });
      }),
    );
    const onChanged = render();
    const user = userEvent.setup();
    await waitFor(() => expect(screen.getByTestId("email-send-out-recipients")).toBeInTheDocument());

    fireEvent.change(screen.getByTestId("email-send-out-recipients"), { target: { value: "jane@customer-a.com\n*@customer-b.de" } });
    await user.type(screen.getByTestId("email-send-out-reason"), "customer B");
    await user.click(screen.getByTestId("email-send-out-apply"));

    await waitFor(() => expect(onChanged).toHaveBeenCalledWith(2));
    expect(sent).toMatchObject({
      expectedVersion: 1,
      sendOut: { enabled: true, outboundRecipients: ["jane@customer-a.com", "*@customer-b.de"], approveExternal: "every" },
      internalDomains: ["contoso.com"],
      reason: "customer B",
    });
  });

  it("is not applied while the page has unsaved changes", async () => {
    render(vi.fn(), true);
    await waitFor(() => expect(screen.getByTestId("email-send-out-disabled")).toBeInTheDocument());
    expect(screen.getByTestId("email-send-out-recipients")).toBeDisabled();
  });

  it("shows a viewer the summary only, without the editor", async () => {
    renderWithProviders(<EmailSendOutEditor integrationId="mail1" canEdit={false} onChanged={vi.fn()} />);
    await waitFor(() => expect(screen.getByTestId("email-send-out-summary")).toBeInTheDocument());
    expect(screen.queryByTestId("email-send-out-recipients")).not.toBeInTheDocument();
  });

  it("refuses a daily cap that is not a whole number from 1 to 500 instead of dropping it", async () => {
    render();
    await waitFor(() => expect(screen.getByTestId("email-send-out-max")).toBeInTheDocument());
    fireEvent.change(screen.getByTestId("email-send-out-max"), { target: { value: "0" } });
    expect(screen.getByTestId("email-send-out-max-invalid")).toBeInTheDocument();
    expect(screen.getByTestId("email-send-out-apply")).toBeDisabled();
    fireEvent.change(screen.getByTestId("email-send-out-max"), { target: { value: "25" } });
    expect(screen.queryByTestId("email-send-out-max-invalid")).not.toBeInTheDocument();
    expect(screen.getByTestId("email-send-out-apply")).not.toBeDisabled();
  });

  it("takes no edit while Apply is pending, so no draft can outlive the version it was built on", async () => {
    let release: () => void = () => {};
    const held = new Promise<void>((resolve) => {
      release = resolve;
    });
    server.use(
      http.put("*/channelstore/channels/:id/email-send-out", async () => {
        await held;
        return HttpResponse.json({ previousVersion: 1, version: 2, changed: true, sendOut: null, internalDomains: [], changes: [], warnings: [] });
      }),
    );
    const onChanged = render();
    const user = userEvent.setup();
    await waitFor(() => expect(screen.getByTestId("email-send-out-recipients")).toBeInTheDocument());
    fireEvent.change(screen.getByTestId("email-send-out-recipients"), { target: { value: "*@customer-b.de" } });
    await user.click(screen.getByTestId("email-send-out-apply"));

    await waitFor(() => expect(screen.getByTestId("email-send-out-recipients")).toBeDisabled());
    for (const id of ["enabled", "domains", "approve-internal", "max", "window", "copy", "replies", "reason"]) {
      expect(screen.getByTestId(`email-send-out-${id}`)).toBeDisabled();
    }
    release();
    await waitFor(() => expect(onChanged).toHaveBeenCalledWith(2));
  });

  it("splits entries on lines and commas, dropping blanks", () => {
    expect(splitEntries(" a@b.com,\n\n*@c.de , ")).toEqual(["a@b.com", "*@c.de"]);
  });
});
