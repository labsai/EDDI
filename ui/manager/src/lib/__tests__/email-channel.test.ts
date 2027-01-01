import { describe, expect, it } from "vitest";
import {
  EMAIL_FIXED_KEYS,
  EMAIL_MAX_ALIASES,
  aiDisclosureEnabled,
  emailConfigProblems,
  emailControlProblems,
  emailRelayHost,
  emailMode,
  emailTargetProblems,
  initialEmailPlatformConfig,
  isOpenTrigger,
  isPlusAddressOf,
  isSenderPattern,
  repliesToThread,
  smimeSign,
  withEmailFixedKeys,
  withoutEmailTargetRules,

  withSmime,
} from "@/lib/email-channel";

const VALID = {
  connection: "exchange-mailbox",
  host: "outlook.office365.com",
  address: "invoices@example.com",
};

describe("email channel rules", () => {
  it("accepts the three required keys and nothing else", () => {
    expect(emailConfigProblems(VALID)).toEqual([]);
  });

  it("names every missing required key", () => {
    expect(emailConfigProblems({})).toEqual(["connectionRequired", "hostRequired", "addressRequired"]);
  });

  it("refuses a ${…} reference as the connection", () => {
    expect(emailConfigProblems({ ...VALID, connection: "${connection:mail}" })).toEqual(["connectionReference"]);
  });

  it("refuses IP literals as the host, v4 and v6", () => {
    expect(emailConfigProblems({ ...VALID, host: "10.0.0.5" })).toEqual(["hostIpLiteral"]);
    expect(emailConfigProblems({ ...VALID, host: "[::1]" })).toEqual(["hostIpLiteral"]);
    expect(emailConfigProblems({ ...VALID, host: "fe80::1" })).toEqual(["hostIpLiteral"]);
  });

  it("allows only ports 993 and 143", () => {
    expect(emailConfigProblems({ ...VALID, port: "143" })).toEqual([]);
    expect(emailConfigProblems({ ...VALID, port: "587" })).toEqual(["port"]);
  });

  it("requires MIME types when attachments are stored, and only then", () => {
    expect(emailConfigProblems({ ...VALID, attachments: "store" })).toEqual(["mimeTypesRequired"]);
    expect(emailConfigProblems({ ...VALID, attachments: "store", attachmentMimeTypes: "application/pdf, image/*" })).toEqual([]);
    expect(emailConfigProblems({ ...VALID, attachments: "metadata" })).toEqual([]);
    expect(emailConfigProblems({ ...VALID, attachmentMimeTypes: "pdf" })).toEqual(["mimeTypesInvalid"]);
  });

  it("checks the numeric ranges at their bounds", () => {
    expect(emailConfigProblems({ ...VALID, pollSeconds: "60", maxMessageBytes: "1024", maxTurnsPerSenderPerDay: "0" })).toEqual([]);
    expect(emailConfigProblems({ ...VALID, pollSeconds: "86400", maxMessageBytes: "52428800", maxTurnsPerSenderPerDay: "100000" })).toEqual([]);
    expect(emailConfigProblems({ ...VALID, pollSeconds: "59" })).toEqual(["pollSeconds"]);
    expect(emailConfigProblems({ ...VALID, pollSeconds: "60.5" })).toEqual(["pollSeconds"]);
    expect(emailConfigProblems({ ...VALID, maxMessageBytes: "52428801" })).toEqual(["maxMessageBytes"]);
    expect(emailConfigProblems({ ...VALID, maxTurnsPerSenderPerDay: "100001" })).toEqual(["maxTurnsPerSenderPerDay"]);
    expect(emailConfigProblems({ ...VALID, maxTurnsPerDay: "-1" })).toEqual(["maxTurnsPerDay"]);
    expect(emailConfigProblems({ ...VALID, acceptedRecipients: "team@lists.example", trustedBounceDomains: "relay.example" })).toEqual([]);
    expect(emailConfigProblems({ ...VALID, acceptedRecipients: "*@lists.example" })).toEqual(["acceptedRecipientsInvalid"]);
    expect(emailConfigProblems({ ...VALID, trustedBounceDomains: "a b" })).toEqual(["trustedBounceDomainsInvalid"]);
    expect(emailConfigProblems({ ...VALID, mode: "trigger", requireSignedRecipient: "true", requireAuthentication: "false" })).toEqual([
      "signedRecipientNeedsAuthentication",
    ]);
  });

  it("wants a budget above zero, or none", () => {
    expect(emailConfigProblems({ ...VALID, dailyCostBudgetUsd: "2.50" })).toEqual([]);
    expect(emailConfigProblems({ ...VALID, dailyCostBudgetUsd: "0" })).toEqual(["dailyCostBudgetUsd"]);
    expect(emailConfigProblems({ ...VALID, dailyCostBudgetUsd: "-1" })).toEqual(["dailyCostBudgetUsd"]);
  });

  it("caps the owner addresses at five", () => {
    const five = "a@x.io,b@x.io,c@x.io,d@x.io,e@x.io";
    expect(emailConfigProblems({ ...VALID, ownerNotifyAddresses: five })).toEqual([]);
    expect(emailConfigProblems({ ...VALID, ownerNotifyAddresses: `${five},f@x.io` })).toEqual(["ownerNotifyTooMany"]);
  });

  it("needs a folder for move:", () => {
    expect(emailConfigProblems({ ...VALID, processedAction: "move:" })).toEqual(["moveFolderRequired"]);
    expect(emailConfigProblems({ ...VALID, processedAction: "move:Processed" })).toEqual([]);
  });

  it("accepts the three sender pattern shapes", () => {
    expect(isSenderPattern("ap@partner.com")).toBe(true);
    expect(isSenderPattern("*@partner.com")).toBe(true);
    expect(isSenderPattern("*@*.partner.com")).toBe(true);
    expect(isSenderPattern("partner.com")).toBe(false);
    expect(isSenderPattern("a*@partner.com")).toBe(false);
    expect(emailConfigProblems({ ...VALID, senderAllowlist: "*@partner.com, nope" })).toEqual(["senderAllowlist"]);
  });

  it("treats an empty allowlist without authentication as an open trigger", () => {
    expect(isOpenTrigger({})).toBe(false);
    expect(isOpenTrigger({ requireAuthentication: "false" })).toBe(true);
    expect(isOpenTrigger({ requireAuthentication: "false", senderAllowlist: " , " })).toBe(true);
    expect(isOpenTrigger({ requireAuthentication: "false", senderAllowlist: "*@example.com" })).toBe(false);
  });

  it("always writes the transport and a mode, trigger unless conversation is chosen", () => {
    // actWhen is not preselected: "addressed" depends on the sender's provider signing To.
    expect(initialEmailPlatformConfig()).toEqual({ mode: "trigger", transport: "imap" });
    // A transport the Manager does not know is written as IMAP; "graph" is kept (email-channel-graph.test.ts).
    expect(withEmailFixedKeys({ ...VALID, transport: "pop3" })).toEqual({ ...VALID, mode: "trigger", ...EMAIL_FIXED_KEYS });
    expect(withEmailFixedKeys({ ...VALID, mode: "whatever" }).mode).toBe("trigger");
    expect(withEmailFixedKeys({ ...VALID, mode: "conversation", smtpHost: "smtp.example.com" }).mode).toBe("conversation");
  });

  it("drops the other mode's keys, so the backend never refuses a hidden value", () => {
    const trigger = withEmailFixedKeys({
      ...VALID,
      smtpHost: "smtp.example.com",
      smtpPort: "465",
      fromName: "Invoices",
      aiDisclosure: "",
      replyTemplate: "{output}",
      correlateThreads: "true",
    });
    // The relay stays: a trigger integration sends its self-test through it.
    expect(trigger).toEqual({
      ...VALID,
      mode: "trigger",
      transport: "imap",
      smtpHost: "smtp.example.com",
      smtpPort: "465",
      fromName: "Invoices",
      correlateThreads: "true",
    });
    const conversation = withEmailFixedKeys({
      ...VALID,
      mode: "conversation",
      smtpHost: "smtp.example.com",
      aiDisclosure: "",
      correlateThreads: "true",
      requireAuthentication: "false",
    });
    expect(conversation).toEqual({ ...VALID, mode: "conversation", transport: "imap", smtpHost: "smtp.example.com", aiDisclosure: "" });
  });
});

describe("email conversation mode rules", () => {
  const CONVERSATION = { ...VALID, mode: "conversation", smtpHost: "smtp.office365.com" };

  it("needs an SMTP host, a DNS name, and port 587 or 465", () => {
    expect(emailConfigProblems(CONVERSATION)).toEqual([]);
    expect(emailConfigProblems({ ...CONVERSATION, smtpHost: "" })).toEqual(["smtpHostRequired"]);
    expect(emailConfigProblems({ ...CONVERSATION, smtpHost: "10.0.0.5" })).toEqual(["smtpHostIpLiteral"]);
    expect(emailConfigProblems({ ...CONVERSATION, smtpHost: "bad host" })).toEqual(["smtpHostInvalid"]);
    expect(emailConfigProblems({ ...CONVERSATION, smtpPort: "465" })).toEqual([]);
    expect(emailConfigProblems({ ...CONVERSATION, smtpPort: "25" })).toEqual(["smtpPort"]);
  });

  it("checks the sender name, the template and disclosure lengths and the reply limit", () => {
    expect(emailConfigProblems({ ...CONVERSATION, fromName: "Support\nBcc: x@evil.example" })).toEqual(["fromNameInvalid"]);
    expect(emailConfigProblems({ ...CONVERSATION, fromName: "x".repeat(101) })).toEqual(["fromNameInvalid"]);
    expect(emailConfigProblems({ ...CONVERSATION, replyTemplate: "x".repeat(4001) })).toEqual(["replyTemplateTooLong"]);
    expect(emailConfigProblems({ ...CONVERSATION, aiDisclosure: "x".repeat(501) })).toEqual(["aiDisclosureTooLong"]);
    expect(emailConfigProblems({ ...CONVERSATION, maxRepliesPerThreadPerHour: "0" })).toEqual(["maxRepliesPerThreadPerHour"]);
    expect(emailConfigProblems({ ...CONVERSATION, maxRepliesPerThreadPerHour: "1000" })).toEqual([]);
  });

  it("ignores conversation fields in trigger mode, and is never an open trigger", () => {
    expect(emailConfigProblems({ ...VALID, smtpHost: "" })).toEqual([]);
    // An SMTP relay set in trigger mode (for the self-test) is still checked.
    expect(emailConfigProblems({ ...VALID, smtpHost: "smtp.example.com" })).toEqual([]);
    expect(emailConfigProblems({ ...VALID, smtpHost: "10.0.0.5" })).toEqual(["smtpHostIpLiteral"]);
    expect(emailConfigProblems({ ...VALID, smtpHost: "smtp.example.com", smtpPort: "25" })).toEqual(["smtpPort"]);
    expect(isOpenTrigger({ ...CONVERSATION, requireAuthentication: "false" })).toBe(false);
  });

  it("reads the disclosure as on unless it is present and empty", () => {
    expect(aiDisclosureEnabled({})).toBe(true);
    expect(aiDisclosureEnabled({ aiDisclosure: "Written by an AI." })).toBe(true);
    expect(aiDisclosureEnabled({ aiDisclosure: " " })).toBe(false);
    expect(emailMode({ mode: "conversation" })).toBe("conversation");
    expect(emailMode({})).toBe("trigger");
  });

  it("reads the mode case-insensitively, as the backend does, and keeps an API-saved CONVERSATION integration's reply settings", () => {
    expect(emailMode({ mode: "CONVERSATION" })).toBe("conversation");
    expect(emailMode({ mode: " Conversation " })).toBe("conversation");
    const saved = withEmailFixedKeys({ ...VALID, mode: "CONVERSATION", smtpHost: "smtp.example.com", honorReplyTo: "true" });
    expect(saved.mode).toBe("conversation");
    expect(saved.smtpHost).toBe("smtp.example.com");
    expect(saved.honorReplyTo).toBe("true");
  });
});

describe("email reply audience rules (email v2 plan §9.1)", () => {
  const CONVERSATION = { ...VALID, mode: "conversation", smtpHost: "smtp.example.com" };
  const THREAD = { ...CONVERSATION, actWhen: "addressed", replyAudience: "thread", replyAllowedRecipients: "*@example.com" };

  it("accepts a thread audience with actWhen addressed and an allowlist", () => {
    expect(emailConfigProblems(THREAD)).toEqual([]);
    expect(repliesToThread(THREAD)).toBe(true);
    expect(repliesToThread(CONVERSATION)).toBe(false);
    expect(repliesToThread({ ...THREAD, mode: "trigger" })).toBe(false);
  });

  it("needs actWhen addressed, an allowlist and the default identity mode", () => {
    expect(emailConfigProblems({ ...THREAD, actWhen: "always" })).toEqual(["replyAudienceNeedsAddressed"]);
    expect(emailConfigProblems({ ...THREAD, replyAllowedRecipients: "" })).toEqual(["replyAllowedRecipientsRequired"]);
    expect(emailConfigProblems({ ...THREAD, identityMode: "integration" })).toEqual(["replyAudienceIdentityMode"]);
    expect(emailConfigProblems({ ...THREAD, identityMode: "perSender" })).toEqual([]);
  });

  it("checks the patterns and the copy limit as the backend does", () => {
    expect(emailConfigProblems({ ...THREAD, replyAllowedRecipients: "*@*" })).toEqual(["replyAllowedRecipientsInvalid"]);
    expect(emailConfigProblems({ ...THREAD, replyAllowedRecipients: "example.com" })).toEqual(["replyAllowedRecipientsInvalid"]);
    expect(emailConfigProblems({ ...THREAD, listAddresses: "lists" })).toEqual(["listAddressesInvalid"]);
    expect(emailConfigProblems({ ...THREAD, maxReplyRecipients: "51" })).toEqual(["maxReplyRecipients"]);
    expect(emailConfigProblems({ ...THREAD, maxReplyRecipients: "50" })).toEqual([]);
  });

  it("drops the thread-only keys unless the audience is the thread", () => {
    const sender = withEmailFixedKeys({ ...THREAD, replyAudience: "sender", listAddresses: "all@example.com", maxReplyRecipients: "3" });
    expect(sender.replyAllowedRecipients).toBeUndefined();
    expect(sender.listAddresses).toBeUndefined();
    expect(sender.maxReplyRecipients).toBeUndefined();
    expect(withEmailFixedKeys(THREAD).replyAllowedRecipients).toBe("*@example.com");
    const trigger = withEmailFixedKeys({ ...THREAD, mode: "trigger" });
    expect(trigger.replyAudience).toBeUndefined();
    expect(trigger.replyAllowedRecipients).toBeUndefined();
  });
});

describe("email addressing rules", () => {
  it("checks the aliases: plain addresses, at most 20, never the mailbox itself", () => {
    expect(emailConfigProblems({ ...VALID, aliases: "ap@example.com, list@example.com" })).toEqual([]);
    expect(emailConfigProblems({ ...VALID, aliases: "not an address" })).toEqual(["aliasesInvalid"]);
    expect(emailConfigProblems({ ...VALID, aliases: "Invoices@Example.com" })).toEqual(["aliasIsAddress"]);
    const many = Array.from({ length: EMAIL_MAX_ALIASES + 1 }, (_, i) => `a${i}@example.com`).join(",");
    expect(emailConfigProblems({ ...VALID, aliases: many })).toEqual(["aliasesTooMany"]);
  });

  it("recognises plus-addresses of the mailbox only", () => {
    expect(isPlusAddressOf("invoices+urgent@example.com", "invoices@example.com")).toBe(true);
    expect(isPlusAddressOf("Invoices+Urgent@EXAMPLE.com", "invoices@example.com")).toBe(true);
    expect(isPlusAddressOf("invoices+@example.com", "invoices@example.com")).toBe(false);
    expect(isPlusAddressOf("sales+invoices@example.com", "invoices@example.com")).toBe(false);
    expect(isPlusAddressOf("invoices+x@other.com", "invoices@example.com")).toBe(false);
  });

  it("checks the targets' mentions, addresses and allowed senders as the backend does", () => {
    const pc = { ...VALID, aliases: "finance-agent@example.com" };
    expect(
      emailTargetProblems(
        [
          { mentions: ["Finance", "ap-team"], addresses: ["finance-agent@example.com"], allowedSenders: ["*@supplier.com"] },
          { mentions: ["legal"], addresses: ["invoices+legal@example.com"] },
        ],
        pc,
      ),
    ).toEqual([]);
    expect(emailTargetProblems([{ mentions: ["@finance"] }], pc)).toEqual(["mentionInvalid"]);
    expect(emailTargetProblems([{ mentions: ["finance"] }, { mentions: ["FINANCE"] }], pc)).toEqual(["mentionDuplicate"]);
    expect(emailTargetProblems([{ mentions: Array.from({ length: 11 }, (_, i) => `m${i}`) }], pc)).toEqual(["mentionsTooMany"]);
    expect(emailTargetProblems([{ addresses: ["finance@example.com"] }], pc)).toEqual(["targetAddressNotReceived"]);
    expect(emailTargetProblems([{ addresses: ["finance"] }], pc)).toEqual(["targetAddressInvalid"]);
    expect(emailTargetProblems([{ addresses: ["finance-agent@example.com"] }, { addresses: ["Finance-Agent@example.com"] }], pc)).toEqual([
      "targetAddressDuplicate",
    ]);
    expect(emailTargetProblems([{ allowedSenders: ["supplier.com"] }], pc)).toEqual(["targetAllowedSendersInvalid"]);
  });

  it("checks the targets' consultable lists as the backend does", () => {
    const finance = { name: "finance", type: "AGENT", targetId: "a1", consultable: ["Legal"] };
    const legal = { name: "legal", type: "AGENT", targetId: "a2" };
    const panel = { name: "panel", type: "GROUP", targetId: "g1" };
    expect(emailTargetProblems([finance, legal], VALID)).toEqual([]);
    expect(emailTargetProblems([{ ...finance, consultable: ["hr"] }, legal], VALID)).toEqual(["consultableUnknown"]);
    expect(emailTargetProblems([{ ...finance, consultable: ["twin"] }, { name: "twin", type: "AGENT", targetId: "a1" }], VALID)).toEqual([
      "consultableSelf",
    ]);
    expect(emailTargetProblems([{ ...finance, consultable: ["panel"] }, panel], VALID)).toEqual(["consultableNotAgent"]);
    expect(emailTargetProblems([{ ...panel, consultable: ["legal"] }, legal], VALID)).toEqual(["consultableNotAgent"]);
    expect(emailTargetProblems([{ ...finance, consultable: Array.from({ length: 11 }, () => "legal") }, legal], VALID)).toEqual([
      "consultableTooMany",
      "consultableDuplicate",
    ]);
    expect(emailTargetProblems([{ ...finance, consultable: ["legal", "LEGAL"] }, legal], VALID)).toEqual(["consultableDuplicate"]);
    expect(emailTargetProblems([finance, { ...legal, observeMode: true }], VALID)).toEqual(["consultableObserver"]);
  });

  it("strips the email-only target fields for any other channel type", () => {
    const target = { name: "a", mentions: ["x"], addresses: ["y@example.com"], allowedSenders: ["*@example.com"], consultable: ["b"] };
    expect(withoutEmailTargetRules(target)).toEqual({ name: "a" });
    expect(target.mentions).toEqual(["x"]);
  });
});

describe("emailControl.smime", () => {
  it("defaults to signing on, and reads required and off", () => {
    expect(smimeSign(null)).toBe(true);
    expect(smimeSign({ smime: {} })).toBe(true);
    expect(smimeSign({ smime: { sign: "required" } })).toBe("required");
    expect(smimeSign({ smime: { sign: false } })).toBe(false);
  });

  it("mirrors the backend: required needs a connection, and a name follows the grammar", () => {
    expect(emailControlProblems(null)).toEqual([]);
    // Without a relay a signing connection has nothing to sign for; Graph's form has no host to ask for.
    const signed = { smime: { connection: "mailbox-smime" } };
    expect(emailControlProblems(signed, emailRelayHost({ transport: "imap" }))).toEqual(["smimeNeedsSmtpHost"]);
    expect(emailControlProblems(signed, emailRelayHost({ transport: "imap", smtpHost: "smtp.example.com" }))).toEqual([]);
    expect(emailControlProblems(signed, emailRelayHost({ transport: "graph" }))).toEqual([]);
    expect(emailControlProblems({ smime: { sign: "required" } })).toEqual(["smimeConnectionRequired"]);
    expect(emailControlProblems({ smime: { sign: "required", connection: "mailbox-smime" } })).toEqual([]);
    expect(emailControlProblems({ smime: { connection: "bad name/x" } })).toEqual(["smimeConnectionInvalid"]);
  });

  it("accepts the ${connection:name} form the backend accepts, and refuses an empty or malformed one", () => {
    const open = "$" + "{connection:";
    expect(emailControlProblems({ smime: { connection: `${open}mailbox-smime}` } })).toEqual([]);
    expect(emailControlProblems({ smime: { connection: `  ${open} mailbox-smime }  ` } })).toEqual([]);
    expect(emailControlProblems({ smime: { sign: "required", connection: `${open}mailbox-smime}` } })).toEqual([]);
    expect(emailControlProblems({ smime: { connection: `${open}}` } })).toEqual(["smimeConnectionInvalid"]);
    expect(emailControlProblems({ smime: { connection: `${open}bad name}` } })).toEqual(["smimeConnectionInvalid"]);
    expect(emailControlProblems({ smime: { connection: `${open}mailbox-smime` } })).toEqual(["smimeConnectionInvalid"]);
  });

  it("a signing connection needs an SMTP host, trigger mode included, unless signing is off", () => {
    expect(emailControlProblems({ smime: { connection: "mailbox-smime" } }, "")).toEqual(["smimeNeedsSmtpHost"]);
    expect(emailControlProblems({ smime: { sign: "required", connection: "mailbox-smime" } }, "  ")).toEqual(["smimeNeedsSmtpHost"]);
    expect(emailControlProblems({ smime: { connection: "mailbox-smime" } }, "smtp.example.com")).toEqual([]);
    expect(emailControlProblems({ smime: { sign: false, connection: "mailbox-smime" } }, "")).toEqual([]);
    // no connection: nothing to sign with, so no host is needed
    expect(emailControlProblems(null, "")).toEqual([]);
    // a caller that does not know the host does not raise it
    expect(emailControlProblems({ smime: { connection: "mailbox-smime" } })).toEqual([]);
  });

  it("writes only what differs from the defaults, and keeps other sections", () => {
    expect(withSmime(null, { sign: true })).toBeNull();
    expect(withSmime(null, { sign: "required", connection: " cert " })).toEqual({ smime: { sign: "required", connection: "cert" } });
    expect(withSmime({ smime: { sign: false } }, { sign: true })).toBeNull();
    expect(withSmime({ senders: { allow: ["a@b.com"] } }, { sign: false })).toEqual({ senders: { allow: ["a@b.com"] }, smime: { sign: false } });
    expect(withSmime({ senders: { allow: [] }, smime: { connection: "x" } }, { sign: true, connection: "" })).toEqual({ senders: { allow: [] } });
  });
});
