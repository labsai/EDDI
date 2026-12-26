import { describe, it, expect, vi } from "vitest";
import { useState } from "react";
import { screen, fireEvent } from "@testing-library/react";
import { renderWithProviders, userEvent } from "@eddi/app-kit/test/test-utils";
import { EmailPlatformFields, EmailSecurityNotes, EmailTargetRules, type EmailTargetRuleValues } from "@/components/channels/email-settings";
import { EMAIL_DEFAULT_INPUT_TEMPLATE } from "@/lib/email-channel";

/** The form wired to real state, so a sequence of edits accumulates. */
function Harness({ initial, onChange }: { initial: Record<string, string>; onChange: (pc: Record<string, string>) => void }) {
  const [pc, setPc] = useState(initial);
  return (
    <EmailPlatformFields
      advancedOpen
      platformConfig={pc}
      onChange={(next) => {
        setPc(next);
        onChange(next);
      }}
    />
  );
}

describe("EmailPlatformFields", () => {
  it("renders the backend defaults without writing them", () => {
    const onChange = vi.fn();
    renderWithProviders(<EmailPlatformFields advancedOpen platformConfig={{}} onChange={onChange} />);

    expect(screen.getByTestId("email-mode-note")).toBeInTheDocument();
    expect(screen.getByTestId("email-port")).toHaveValue("993");
    expect(screen.getByTestId("email-processed-action")).toHaveValue("flag");
    expect(screen.getByTestId("email-identity-mode")).toHaveValue("perSender");
    expect(screen.getByTestId("email-attachments")).toHaveValue("drop");
    expect(screen.getByTestId("email-require-authentication")).toBeChecked();
    expect(screen.getByTestId("email-correlate-threads")).not.toBeChecked();
    expect(screen.getByTestId("email-strip-quoted-history")).toBeChecked();
    expect(screen.getByTestId("email-folder")).toHaveAttribute("placeholder", "INBOX");
    expect(screen.getByTestId("email-poll-seconds")).toHaveAttribute("placeholder", "60");
    expect(screen.getByTestId("email-max-message-bytes")).toHaveAttribute("placeholder", "26214400");
    expect(screen.getByTestId("email-max-turns")).toHaveAttribute("placeholder", "50");
    expect(screen.getByTestId("email-input-template")).toHaveAttribute("placeholder", EMAIL_DEFAULT_INPUT_TEMPLATE);
    expect(onChange).not.toHaveBeenCalled();
    // The required fields say they are missing.
    expect(screen.getByTestId("email-problem-connectionRequired")).toBeInTheDocument();
    expect(screen.getByTestId("email-problem-hostRequired")).toBeInTheDocument();
    expect(screen.getByTestId("email-problem-addressRequired")).toBeInTheDocument();
  });

  it("writes the recipient, delivery-report and daily-limit settings, off by default", async () => {
    const user = userEvent.setup();
    const onChange = vi.fn();
    renderWithProviders(<Harness initial={{}} onChange={onChange} />);
    expect(screen.getByTestId("email-require-signed-recipient")).not.toBeChecked();

    await user.type(screen.getByTestId("email-max-turns-per-day"), "200");
    await user.click(screen.getByTestId("email-require-signed-recipient"));
    fireEvent.change(screen.getByTestId("email-accepted-recipients"), { target: { value: "team@lists.example" } });
    fireEvent.change(screen.getByTestId("email-trusted-bounce-domains"), { target: { value: "relay.example" } });

    expect(onChange).toHaveBeenLastCalledWith({
      maxTurnsPerDay: "200",
      requireSignedRecipient: "true",
      acceptedRecipients: "team@lists.example",
      trustedBounceDomains: "relay.example",
    });
  });

  it("writes only the keys the user set, and removes a cleared one", async () => {
    const user = userEvent.setup();
    const onChange = vi.fn();
    renderWithProviders(<Harness initial={{}} onChange={onChange} />);

    await user.type(screen.getByTestId("email-host"), "imap.example.com");
    await user.selectOptions(screen.getByTestId("email-port"), "143");
    await user.click(screen.getByTestId("email-correlate-threads"));
    await user.type(screen.getByTestId("email-folder"), "X");
    await user.clear(screen.getByTestId("email-folder"));

    expect(onChange).toHaveBeenLastCalledWith({ host: "imap.example.com", port: "143", correlateThreads: "true" });
    expect(screen.queryByTestId("email-problem-hostRequired")).toBeNull();
  });

  it("writes move:<folder> for the move action", async () => {
    const user = userEvent.setup();
    const onChange = vi.fn();
    renderWithProviders(<Harness initial={{}} onChange={onChange} />);

    await user.selectOptions(screen.getByTestId("email-processed-action"), "move");
    expect(screen.getByTestId("email-problem-moveFolderRequired")).toBeInTheDocument();
    await user.type(screen.getByTestId("email-move-folder"), "Done");
    expect(onChange).toHaveBeenLastCalledWith({ processedAction: "move:Done" });
    expect(screen.queryByTestId("email-problem-moveFolderRequired")).toBeNull();
  });

  it("warns that anyone can trigger the agent when there is no allowlist and no authentication", async () => {
    const user = userEvent.setup();
    renderWithProviders(<Harness initial={{}} onChange={vi.fn()} />);
    expect(screen.queryByTestId("email-open-trigger-warning")).toBeNull();

    await user.click(screen.getByTestId("email-require-authentication"));
    expect(screen.getByTestId("email-open-trigger-warning")).toBeInTheDocument();

    await user.type(screen.getByTestId("email-sender-allowlist"), "*@example.com");
    expect(screen.queryByTestId("email-open-trigger-warning")).toBeNull();
  });

  it("requires MIME types once attachments are stored", async () => {
    const user = userEvent.setup();
    renderWithProviders(<Harness initial={{}} onChange={vi.fn()} />);
    expect(screen.queryByTestId("email-problem-mimeTypesRequired")).toBeNull();

    await user.selectOptions(screen.getByTestId("email-attachments"), "store");
    expect(screen.getByTestId("email-problem-mimeTypesRequired")).toBeInTheDocument();

    fireEvent.change(screen.getByTestId("email-attachment-mime-types"), { target: { value: "application/pdf" } });
    expect(screen.queryByTestId("email-problem-mimeTypesRequired")).toBeNull();
  });

  it("refuses an IP literal as the host", () => {
    renderWithProviders(<EmailPlatformFields platformConfig={{ host: "192.168.1.10" }} onChange={vi.fn()} />);
    expect(screen.getByTestId("email-problem-hostIpLiteral")).toBeInTheDocument();
  });
});

describe("EmailPlatformFields — conversation mode", () => {
  const BASE = { mode: "conversation", connection: "mailbox", host: "imap.example.com", address: "support@example.com" };

  it("switching to conversation shows the reply fields, forces authentication and drops the trigger-only key", async () => {
    const user = userEvent.setup();
    const onChange = vi.fn();
    renderWithProviders(<Harness initial={{ correlateThreads: "true", requireAuthentication: "false" }} onChange={onChange} />);
    expect(screen.queryByTestId("email-replies-section")).toBeNull();

    await user.selectOptions(screen.getByTestId("email-mode"), "conversation");

    expect(onChange).toHaveBeenLastCalledWith({ mode: "conversation", transport: "imap" });
    expect(screen.getByTestId("email-replies-section")).toBeInTheDocument();
    expect(screen.getByTestId("email-require-authentication")).toBeChecked();
    expect(screen.getByTestId("email-require-authentication")).toBeDisabled();
    expect(screen.queryByTestId("email-correlate-threads")).toBeNull();
    expect(screen.getByTestId("email-smtp-port")).toHaveValue("587");
    expect(screen.getByTestId("email-max-replies")).toHaveAttribute("placeholder", "5");
    expect(screen.getByTestId("email-thread-participants")).toHaveValue("originalSenderOnly");
    expect(screen.getByTestId("email-ai-disclosure")).toHaveAttribute("placeholder", "This reply was written by an AI assistant.");
    expect(screen.getByTestId("email-problem-smtpHostRequired")).toBeInTheDocument();
  });

  it("switching back to trigger drops every reply key, and keeps the SMTP relay for the self-test", async () => {
    const user = userEvent.setup();
    const onChange = vi.fn();
    renderWithProviders(<Harness initial={{ ...BASE, smtpHost: "smtp.example.com", aiDisclosure: "", honorReplyTo: "true" }} onChange={onChange} />);

    await user.selectOptions(screen.getByTestId("email-mode"), "trigger");

    expect(onChange).toHaveBeenLastCalledWith({
      mode: "trigger",
      transport: "imap",
      connection: "mailbox",
      host: "imap.example.com",
      address: "support@example.com",
      smtpHost: "smtp.example.com",
    });
  });

  it("switching the disclosure off writes an empty value and warns; on again restores the default", async () => {
    const user = userEvent.setup();
    const onChange = vi.fn();
    renderWithProviders(<Harness initial={{ ...BASE, smtpHost: "smtp.example.com" }} onChange={onChange} />);
    expect(screen.queryByTestId("email-ai-disclosure-warning")).toBeNull();

    await user.click(screen.getByTestId("email-ai-disclosure-enabled"));
    expect(onChange).toHaveBeenLastCalledWith({ ...BASE, smtpHost: "smtp.example.com", aiDisclosure: "" });
    expect(screen.getByTestId("email-ai-disclosure-warning")).toBeInTheDocument();
    expect(screen.queryByTestId("email-ai-disclosure")).toBeNull();

    await user.click(screen.getByTestId("email-ai-disclosure-enabled"));
    expect(onChange).toHaveBeenLastCalledWith({ ...BASE, smtpHost: "smtp.example.com" });
  });

  it("warns about Reply-To when it is honoured, and writes the reply keys the user set", async () => {
    const user = userEvent.setup();
    const onChange = vi.fn();
    renderWithProviders(<Harness initial={{ ...BASE }} onChange={onChange} />);

    await user.type(screen.getByTestId("email-smtp-host"), "smtp.example.com");
    await user.selectOptions(screen.getByTestId("email-smtp-port"), "465");
    await user.click(screen.getByTestId("email-honor-reply-to"));
    expect(screen.getByTestId("email-honor-reply-to-warning")).toBeInTheDocument();
    fireEvent.change(screen.getByTestId("email-reply-template"), { target: { value: "{output}\n-- Support" } });

    expect(onChange).toHaveBeenLastCalledWith({
      ...BASE,
      smtpHost: "smtp.example.com",
      smtpPort: "465",
      honorReplyTo: "true",
      replyTemplate: "{output}\n-- Support",
    });
    expect(screen.queryByTestId("email-problem-smtpHostRequired")).toBeNull();
  });
});

describe("EmailPlatformFields — reply audience", () => {
  const BASE = { mode: "conversation", connection: "mailbox", host: "imap.example.com", address: "support@example.com", smtpHost: "smtp.example.com" };

  it("defaults to the sender only and shows no thread fields", () => {
    renderWithProviders(<Harness initial={{ ...BASE }} onChange={vi.fn()} />);
    expect(screen.getByTestId("email-reply-audience")).toHaveValue("sender");
    expect(screen.queryByTestId("email-reply-allowed-recipients")).toBeNull();
    expect(screen.queryByTestId("email-reply-audience-warning")).toBeNull();
  });

  it("choosing the thread preselects actWhen addressed, warns about memory and asks for the allowlist", async () => {
    const user = userEvent.setup();
    const onChange = vi.fn();
    renderWithProviders(<Harness initial={{ ...BASE, actWhen: "always" }} onChange={onChange} />);

    await user.selectOptions(screen.getByTestId("email-reply-audience"), "thread");

    expect(onChange).toHaveBeenLastCalledWith({ ...BASE, transport: "imap", actWhen: "addressed", replyAudience: "thread" });
    expect(screen.getByTestId("email-reply-audience-warning")).toBeInTheDocument();
    expect(screen.getByTestId("email-problem-replyAllowedRecipientsRequired")).toBeInTheDocument();
    expect(screen.getByTestId("email-max-reply-recipients")).toHaveAttribute("placeholder", "10");

    await user.type(screen.getByTestId("email-reply-allowed-recipients"), "*@example.com");
    expect(screen.queryByTestId("email-problem-replyAllowedRecipientsRequired")).toBeNull();
  });

  it("a saved THREAD value (any case, padded) gets the thread note, not the never-copied one", () => {
    renderWithProviders(<Harness initial={{ ...BASE, actWhen: "addressed", replyAudience: " THREAD " }} onChange={vi.fn()} />);
    expect(screen.getByTestId("email-mode-note").textContent ?? "").toContain("other To and Cc recipients");
  });

  it("going back to the sender drops the keys only the thread reads", async () => {
    const user = userEvent.setup();
    const onChange = vi.fn();
    renderWithProviders(
      <Harness
        initial={{ ...BASE, actWhen: "addressed", replyAudience: "thread", replyAllowedRecipients: "*@example.com", listAddresses: "all@example.com" }}
        onChange={onChange}
      />,
    );

    await user.selectOptions(screen.getByTestId("email-reply-audience"), "sender");

    expect(onChange).toHaveBeenLastCalledWith({ ...BASE, transport: "imap", actWhen: "addressed", replyAudience: "sender" });
    expect(screen.queryByTestId("email-reply-allowed-recipients")).toBeNull();
  });
});

describe("EmailSecurityNotes", () => {
  it("explains the per-mailbox Exchange restriction", () => {
    renderWithProviders(<EmailSecurityNotes />);
    const text = screen.getByTestId("email-exchange-note").textContent ?? "";
    expect(text).toContain("Add-MailboxPermission");
    expect(text).toContain("IMAP.AccessAsApp");
    expect(screen.queryByTestId("email-dkim-note")).toBeNull();
  });

  it("in conversation mode, names the DKIM/DMARC requirement for replies and how suppressions are cleared", () => {
    renderWithProviders(<EmailSecurityNotes conversation />);
    expect(screen.getByTestId("email-dkim-note").textContent).toContain("DKIM");
    expect(screen.getByTestId("email-bounce-note").textContent).toContain("email-suppressions/clear");
  });
});

describe("EmailPlatformFields — addressing", () => {
  it("shows the backend default actWhen, writes a choice, and checks the aliases", async () => {
    const user = userEvent.setup();
    const onChange = vi.fn();
    renderWithProviders(<Harness initial={{ address: "invoices@example.com" }} onChange={onChange} />);

    expect(screen.getByTestId("email-act-when")).toHaveValue("always");
    await user.selectOptions(screen.getByTestId("email-act-when"), "addressed");
    expect(onChange).toHaveBeenLastCalledWith({ address: "invoices@example.com", actWhen: "addressed" });

    await user.type(screen.getByTestId("email-aliases"), "invoices@example.com");
    expect(screen.getByTestId("email-problem-aliasIsAddress")).toBeInTheDocument();
    await user.clear(screen.getByTestId("email-aliases"));
    await user.type(screen.getByTestId("email-aliases"), "ap@example.com");
    expect(screen.queryByTestId("email-problem-aliasIsAddress")).toBeNull();
    expect(onChange).toHaveBeenLastCalledWith({ address: "invoices@example.com", actWhen: "addressed", aliases: "ap@example.com" });
  });

  it("shows a stored actWhen the way the backend reads it: case and surrounding spaces ignored", () => {
    // The backend matches the id case-insensitively after trimming, so " Addressed "
    // runs as addressed; the selector must not fall back to its first option.
    renderWithProviders(<EmailPlatformFields advancedOpen platformConfig={{ actWhen: " Addressed " }} onChange={vi.fn()} />);
    expect(screen.getByTestId("email-act-when")).toHaveValue("addressed");
  });
});

describe("EmailTargetRules", () => {
  function RulesHarness({ onChange }: { onChange: (rules: EmailTargetRuleValues) => void }) {
    const [rules, setRules] = useState<EmailTargetRuleValues>({ mentions: ["finance"] });
    return (
      <EmailTargetRules
        target={rules}
        index={0}
        onChange={(next) => {
          setRules(next);
          onChange(next);
        }}
      />
    );
  }

  it("edits the three lists as comma-separated text, keeps what is typed, drops an emptied key and the @ of a handle", async () => {
    const user = userEvent.setup();
    const onChange = vi.fn();
    renderWithProviders(<RulesHarness onChange={onChange} />);

    const mentions = screen.getByTestId("email-target-mentions-0");
    expect(mentions).toHaveValue("finance");
    await user.type(mentions, ", @ap-team");
    expect(mentions).toHaveValue("finance, @ap-team");
    expect(onChange).toHaveBeenLastCalledWith({ mentions: ["finance", "ap-team"] });

    await user.type(screen.getByTestId("email-target-addresses-0"), "invoices+finance@example.com");
    await user.type(screen.getByTestId("email-target-allowed-senders-0"), "*@supplier.com");
    expect(onChange).toHaveBeenLastCalledWith({
      mentions: ["finance", "ap-team"],
      addresses: ["invoices+finance@example.com"],
      allowedSenders: ["*@supplier.com"],
    });

    await user.clear(mentions);
    expect(onChange).toHaveBeenLastCalledWith({ addresses: ["invoices+finance@example.com"], allowedSenders: ["*@supplier.com"] });
  });
});

describe("EmailPlatformFields — sending and S/MIME", () => {
  const TRIGGER = { mode: "trigger", connection: "mailbox", host: "imap.example.com", address: "support@example.com" };

  it("shows the SMTP relay in trigger mode too, as used only for the self-test", () => {
    renderWithProviders(<EmailPlatformFields platformConfig={TRIGGER} onChange={vi.fn()} />);
    expect(screen.getByTestId("email-smtp-host")).toBeInTheDocument();
    expect(screen.getByTestId("email-smtp-trigger-hint")).toBeInTheDocument();
    expect(screen.queryByTestId("email-replies-section")).toBeNull();
    // No SMTP host is needed in trigger mode.
    expect(screen.queryByTestId("email-problem-smtpHostRequired")).toBeNull();
  });

  it("hides the S/MIME settings when the caller does not handle emailControl", () => {
    renderWithProviders(<EmailPlatformFields platformConfig={TRIGGER} onChange={vi.fn()} />);
    expect(screen.queryByTestId("email-smime-section")).toBeNull();
  });

  it("defaults to signing on and writes required with the connection", async () => {
    const user = userEvent.setup();
    const onEmailControlChange = vi.fn();
    function ControlHarness() {
      const [control, setControl] = useState<Record<string, unknown> | null>(null);
      return (
        <EmailPlatformFields
          platformConfig={TRIGGER}
          onChange={vi.fn()}
          emailControl={control}
          onEmailControlChange={(next) => {
            setControl(next);
            onEmailControlChange(next);
          }}
        />
      );
    }
    renderWithProviders(<ControlHarness />);

    expect(screen.getByTestId("email-smime-sign")).toHaveValue("true");
    await user.selectOptions(screen.getByTestId("email-smime-sign"), "required");
    expect(onEmailControlChange).toHaveBeenLastCalledWith({ smime: { sign: "required" } });
    expect(screen.getByTestId("email-problem-smimeConnectionRequired")).toBeInTheDocument();

    await user.type(screen.getByTestId("email-smime-connection"), "cert");
    expect(onEmailControlChange).toHaveBeenLastCalledWith({ smime: { sign: "required", connection: "cert" } });
    expect(screen.queryByTestId("email-problem-smimeConnectionRequired")).toBeNull();

    await user.selectOptions(screen.getByTestId("email-smime-sign"), "false");
    expect(onEmailControlChange).toHaveBeenLastCalledWith({ smime: { sign: false, connection: "cert" } });
    expect(screen.getByTestId("email-smime-connection")).toBeDisabled();
  });

  it("follows a list changed underneath it and keeps the separator just typed", async () => {
    const user = userEvent.setup();
    const onChange = vi.fn();
    const { rerender } = renderWithProviders(<EmailTargetRules target={{ mentions: ["Finance"] }} index={0} onChange={onChange} />);
    const mentions = screen.getByTestId("email-target-mentions-0");
    await user.type(mentions, ", ");
    rerender(<EmailTargetRules target={{ mentions: ["finance"] }} index={0} onChange={onChange} />);
    expect(mentions).toHaveValue("finance, ");
    await user.type(mentions, "legal");
    expect(onChange).toHaveBeenLastCalledWith({ mentions: ["finance", "legal"] });
  });
});

describe("EmailPlatformFields — Microsoft Graph", () => {
  const BASE = { connection: "graph-mail", address: "support@example.com", mailbox: "support@example.com" };

  it.each([["trigger"], ["conversation"]])("in %s mode hides the SMTP relay and S/MIME, and keeps the sender name", (mode) => {
    renderWithProviders(
      <EmailPlatformFields advancedOpen platformConfig={{ ...BASE, mode, transport: "graph" }} onChange={vi.fn()} onEmailControlChange={vi.fn()} />,
    );
    expect(screen.getByTestId("email-sending-section")).toBeInTheDocument();
    expect(screen.queryByTestId("email-smtp-host")).toBeNull();
    expect(screen.queryByTestId("email-smtp-port")).toBeNull();
    expect(screen.queryByTestId("email-smtp-trigger-hint")).toBeNull();
    expect(screen.queryByTestId("email-smime-section")).toBeNull();
    expect(screen.getByTestId("email-from-name")).toBeInTheDocument();
  });

  it("switching to Graph drops S/MIME, which the form then hides, and keeps the other email controls", async () => {
    const user = userEvent.setup();
    const onEmailControlChange = vi.fn();
    renderWithProviders(
      <EmailPlatformFields advancedOpen platformConfig={{ ...BASE, mode: "conversation" }} onChange={vi.fn()}
        emailControl={{ smime: { sign: "required", connection: "cert" }, replyReview: "always" }} onEmailControlChange={onEmailControlChange} />,
    );
    await user.selectOptions(screen.getByTestId("email-transport"), "graph");
    expect(onEmailControlChange).toHaveBeenCalledExactlyOnceWith({ replyReview: "always" });
  });

  it("the same form over IMAP shows the relay and S/MIME", () => {
    renderWithProviders(
      <EmailPlatformFields advancedOpen platformConfig={{ ...BASE, mode: "trigger" }} onChange={vi.fn()} onEmailControlChange={vi.fn()} />,
    );
    expect(screen.getByTestId("email-smtp-host")).toBeInTheDocument();
    expect(screen.getByTestId("email-smtp-port")).toBeInTheDocument();
    expect(screen.getByTestId("email-smtp-trigger-hint")).toBeInTheDocument();
    expect(screen.getByTestId("email-smime-section")).toBeInTheDocument();
  });
});
