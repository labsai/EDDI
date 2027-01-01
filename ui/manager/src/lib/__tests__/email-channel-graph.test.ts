import { describe, expect, it } from "vitest";
import { emailConfigProblems, emailTransport, withEmailFixedKeys } from "@/lib/email-channel";

const GRAPH = {
  transport: "graph",
  connection: "graph-mail",
  address: "support@example.com",
  processedAction: "move:EDDI Processed",
};

describe("email channel over Microsoft Graph", () => {
  it("needs no host, port or SMTP relay", () => {
    expect(emailConfigProblems(GRAPH)).toEqual([]);
    expect(emailConfigProblems({ ...GRAPH, mode: "conversation" })).toEqual([]);
  });

  it("requires processed mail to be moved", () => {
    expect(emailConfigProblems({ ...GRAPH, processedAction: "flag" })).toEqual(["graphMoveRequired"]);
    const withoutAction: Record<string, string> = { ...GRAPH };
    delete withoutAction.processedAction;
    expect(emailConfigProblems(withoutAction)).toEqual(["graphMoveRequired"]);
  });

  it("takes an address or an Entra object id as mailbox and canary", () => {
    expect(emailConfigProblems({ ...GRAPH, mailbox: "1b2c3d4e-0000-4000-8000-00000000abcd" })).toEqual([]);
    expect(emailConfigProblems({ ...GRAPH, mailbox: "not a mailbox" })).toEqual(["mailboxInvalid"]);
    expect(emailConfigProblems({ ...GRAPH, canaryMailbox: "nope" })).toEqual(["canaryInvalid"]);
    expect(emailConfigProblems({ ...GRAPH, canaryMailbox: "SUPPORT@example.com" })).toEqual(["canarySameMailbox"]);
    expect(emailConfigProblems({ ...GRAPH, canaryMailbox: "ceo@example.com" })).toEqual([]);
  });

  it("drops the other transport's keys when saving", () => {
    const saved = withEmailFixedKeys({ ...GRAPH, host: "imap.example.com", port: "993", smtpHost: "smtp.example.com", canaryMailbox: "ceo@example.com" });
    expect(saved.transport).toBe("graph");
    expect(saved.host).toBeUndefined();
    expect(saved.port).toBeUndefined();
    expect(saved.smtpHost).toBeUndefined();
    expect(saved.canaryMailbox).toBe("ceo@example.com");
    const imap = withEmailFixedKeys({ connection: "c", host: "imap.example.com", address: "a@example.com", mailbox: "x@example.com" });
    expect(imap.transport).toBe("imap");
    expect(imap.mailbox).toBeUndefined();
  });

  it("reads the transport case-insensitively and defaults to imap", () => {
    expect(emailTransport({ transport: " GRAPH " })).toBe("graph");
    expect(emailTransport({})).toBe("imap");
  });
});
