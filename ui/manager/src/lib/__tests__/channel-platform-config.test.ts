import { describe, expect, it } from "vitest";
import { platformConfigForType, adoptStoredVersion, emptiesSenderAllowlist } from "@/lib/channel-platform-config";

describe("emptiesSenderAllowlist", () => {
  it("is true only when a non-empty stored allowlist would be saved empty", () => {
    expect(emptiesSenderAllowlist({ senderAllowlist: "a@x.com" }, {})).toBe(true);
    expect(emptiesSenderAllowlist({ senderAllowlist: "a@x.com" }, { senderAllowlist: " , " })).toBe(true);
    expect(emptiesSenderAllowlist({ senderAllowlist: "a@x.com" }, { senderAllowlist: "b@x.com" })).toBe(false);
    expect(emptiesSenderAllowlist({}, {})).toBe(false);
    expect(emptiesSenderAllowlist(undefined, {})).toBe(false);
  });
});

const WEBHOOK = {
  signingSecret: "${vault:hook-secret}",
  signatureScheme: "generic-hmac",
  signatureHeader: "X-Sig",
  conversationStrategy: "correlate",
  correlationKeyPath: "/id",
  inputTemplate: "New {event.type}",
};
const EMAIL = {
  mode: "trigger",
  transport: "imap",
  connection: "exchange-mailbox",
  host: "outlook.office365.com",
  address: "invoices@example.com",
  inputTemplate: "Email from {mail.from}",
};
const SLACK = {
  channelId: "C0123ABCDEF",
  botToken: "${vault:slack-bot}",
  signingSecret: "${vault:slack-signing}",
  hitlApprovalChannel: "C0999",
};
const FIXED = { mode: "trigger", transport: "imap" };

describe("platformConfigForType", () => {
  it("webhook → email keeps nothing but the fixed mode and transport", () => {
    expect(platformConfigForType("email", "webhook", WEBHOOK)).toEqual(FIXED);
  });

  it("slack → email drops the Slack credentials too", () => {
    expect(platformConfigForType("email", "slack", SLACK)).toEqual(FIXED);
  });

  it("email → webhook drops every email key, the shared-name inputTemplate included", () => {
    expect(platformConfigForType("webhook", "email", EMAIL)).toEqual({});
  });

  it("email → slack starts empty", () => {
    expect(platformConfigForType("slack", "email", EMAIL)).toEqual({});
  });

  it("slack ↔ webhook does not carry the signing secret, whose meaning differs", () => {
    expect(platformConfigForType("slack", "webhook", WEBHOOK)).toEqual({});
    expect(platformConfigForType("webhook", "slack", SLACK)).toEqual({});
  });

  it("keeps a new-type key a legacy document already carried", () => {
    expect(platformConfigForType("slack", "webhook", { ...WEBHOOK, channelId: "C42" })).toEqual({ channelId: "C42" });
  });

  it("does not resurrect stale keys across a round trip", () => {
    const toEmail = platformConfigForType("email", "webhook", WEBHOOK);
    expect(platformConfigForType("webhook", "email", toEmail)).toEqual({});
    const toWebhook = platformConfigForType("webhook", "email", EMAIL);
    expect(platformConfigForType("email", "webhook", toWebhook)).toEqual(FIXED);
  });

  it("leaves the config alone when the type does not change, and starts an unknown type empty", () => {
    expect(platformConfigForType("email", "email", EMAIL)).toEqual(EMAIL);
    expect(platformConfigForType("teams", "slack", SLACK)).toEqual({});
    expect(platformConfigForType("webhook", "slack", null)).toEqual({});
  });
});

describe("adoptStoredVersion — the approval gate is applied on its own", () => {
  const target = (extra: Record<string, unknown> = {}) => ({ name: "support", type: "AGENT", targetId: "a1", triggers: [], ...extra });
  const config = (targets: unknown[], defaultTargetName = "support") => ({ name: "n", platformConfig: {} as Record<string, string>, targets, defaultTargetName });

  it("keeps the user's routing but takes the stored approval fields of a target the store holds", () => {
    const base = config([target()]);
    const draft = config([target({ triggers: ["help"] })]);
    const stored = config([target({ approvalPolicy: "everyTurn", readOnlyTools: ["kb_search"] })]);

    const merged = adoptStoredVersion(draft, base, stored) as unknown as { targets: Record<string, unknown>[] };

    expect(merged.targets[0]).toMatchObject({ triggers: ["help"], approvalPolicy: "everyTurn", readOnlyTools: ["kb_search"] });
  });

  it("takes the stored send-out flag too: a Settings save must not turn a revoked grant back on", () => {
    const base = config([target({ sendOutTarget: true })]);
    const draft = config([target({ sendOutTarget: true, triggers: ["help"] })]);
    const stored = config([target({ sendOutTarget: false })]);

    const merged = adoptStoredVersion(draft, base, stored) as unknown as { targets: Record<string, unknown>[] };

    expect(merged.targets[0]!.sendOutTarget).toBe(false);
  });

  it("keeps a Settings approval edit the section did not write, and takes the stored value when both sides changed it", () => {
    const base = config([target({ approvalPolicy: "none", rejectedReply: "no" })]);
    const draft = config([target({ approvalPolicy: "everyTurn", rejectedReply: "mine" })]);
    const stored = config([target({ approvalPolicy: "none", rejectedReply: "theirs" })]);

    const merged = adoptStoredVersion(draft, base, stored) as unknown as { targets: Record<string, unknown>[] };

    expect(merged.targets[0]).toMatchObject({ approvalPolicy: "everyTurn", rejectedReply: "theirs" });
  });

  it("restores no approval fields onto a draft that is no longer an email channel", () => {
    const base = { ...config([target({ approvalPolicy: "none" })]), channelType: "email" };
    const draft = { ...config([target({ triggers: ["help"] })]), channelType: "slack" };
    const stored = { ...config([target({ approvalPolicy: "everyTurn" })]), channelType: "email" };

    const merged = adoptStoredVersion(draft, base, stored) as unknown as { targets: Record<string, unknown>[] };

    expect(merged.targets[0]).not.toHaveProperty("approvalPolicy");
  });

  it("keeps the stored approval policy on a target renamed while the Apply was in flight", () => {
    const base = config([target({ name: "support", approvalPolicy: "none" })]);
    const draft = config([target({ name: "helpdesk", approvalPolicy: "none" })]);
    const stored = config([target({ name: "support", approvalPolicy: "everyTurn" })]);

    const merged = adoptStoredVersion(draft, base, stored) as unknown as { targets: Record<string, unknown>[] };

    expect(merged.targets[0]).toMatchObject({ name: "helpdesk", approvalPolicy: "everyTurn" });
  });

  it("takes no approval fields from the store onto a non-email draft whose routing was not edited", () => {
    const base = { ...config([target({ approvalPolicy: "none" })]), channelType: "email" };
    const draft = { ...config([target({ approvalPolicy: "none" })]), channelType: "slack" };
    const stored = { ...config([target({ approvalPolicy: "everyTurn", rejectedReply: "no" })]), channelType: "email" };

    const merged = adoptStoredVersion(draft, base, stored) as unknown as { targets: Record<string, unknown>[] };

    expect(merged.targets[0]).not.toHaveProperty("approvalPolicy");
    expect(merged.targets[0]).not.toHaveProperty("rejectedReply");
  });
  it("a removed and re-added target of the same agent keeps its own policy; a renamed one still takes the stored fields", () => {
    const base = config([target({ approvalPolicy: "none" })]);
    const stored = config([target({ approvalPolicy: "everyTurn" })]);
    const identity = { baseKeys: ["k0"] };

    const recreated = config([target({ name: "fresh", approvalPolicy: "actions" })], "fresh");
    const merged = adoptStoredVersion(recreated, base, stored, { ...identity, draftKeys: ["k-new"] }) as unknown as {
      targets: Record<string, unknown>[];
    };
    expect(merged.targets[0]).toMatchObject({ name: "fresh", approvalPolicy: "actions" });

    const renamed = config([target({ name: "help", approvalPolicy: "none" })], "help");
    const mergedRenamed = adoptStoredVersion(renamed, base, stored, { ...identity, draftKeys: ["k0"] }) as unknown as {
      targets: Record<string, unknown>[];
    };
    expect(mergedRenamed.targets[0]).toMatchObject({ name: "help", approvalPolicy: "everyTurn" });
  });

  it("copies no stored policy onto a card whose agent the user changed", () => {
    const base = config([target({ approvalPolicy: "everyTurn" })]);
    const stored = config([target({ approvalPolicy: "none", readOnlyTools: ["kb_search"] })]);
    const otherAgent = config([target({ targetId: "another-agent", approvalPolicy: "everyTurn" })]);
    const merged = adoptStoredVersion(otherAgent, base, stored, { baseKeys: ["k0"], draftKeys: ["k0"] }) as unknown as {
      targets: Record<string, unknown>[];
    };
    expect(merged.targets[0]).toMatchObject({ targetId: "another-agent", approvalPolicy: "everyTurn" });
    expect(merged.targets[0]).not.toHaveProperty("readOnlyTools");
  });

  it("follows the channel type the save writes: a stored type change drops the approval fields of an edited draft", () => {
    const base = { ...config([target({ approvalPolicy: "none" })]), channelType: "email" };
    const draft = { ...config([target({ approvalPolicy: "actions", triggers: ["help"] })]), channelType: "email" };
    const stored = { ...config([target({ approvalPolicy: "none" })]), channelType: "slack" };

    const merged = adoptStoredVersion(draft, base, stored) as unknown as { targets: Record<string, unknown>[] };

    expect(merged.targets[0]).not.toHaveProperty("approvalPolicy");
  });

  it("keeps the policy a new target was created with", () => {
    const base = config([target()]);
    const draft = config([target(), target({ name: "fresh", targetId: "a2", approvalPolicy: "actions" })]);
    const stored = config([target({ approvalPolicy: "everyTurn" })]);

    const merged = adoptStoredVersion(draft, base, stored) as unknown as { targets: Record<string, unknown>[] };

    expect(merged.targets[1]).toMatchObject({ name: "fresh", approvalPolicy: "actions" });
  });
});

describe("adoptStoredVersion — the send-out settings are applied on their own", () => {
  const cfg = (emailControl: Record<string, unknown>) => ({ name: "n", platformConfig: {} as Record<string, string>, emailControl });

  it("keeps the stored recipients when another emailControl field was edited meanwhile", () => {
    const base = cfg({ sendOut: { outboundRecipients: ["a@x.com", "b@x.com"] } });
    const draft = cfg({ sendOut: { outboundRecipients: ["a@x.com", "b@x.com"] }, replyReview: { x: 1 } });
    const stored = cfg({ sendOut: { outboundRecipients: ["a@x.com"] } });

    const merged = adoptStoredVersion(draft, base, stored) as unknown as { emailControl: Record<string, unknown> };

    expect(merged.emailControl.sendOut).toEqual({ outboundRecipients: ["a@x.com"] });
    expect(merged.emailControl.replyReview).toEqual({ x: 1 });
  });

  it("keeps an internal-domains edit the user made since the seed, and adopts the stored list when it is untouched", () => {
    const base = cfg({ internalDomains: ["a.com"], sendOut: { outboundRecipients: [] } });
    const stored = cfg({ internalDomains: ["a.com", "stored.com"], sendOut: { outboundRecipients: ["x@y.com"] } });

    const edited = adoptStoredVersion(cfg({ internalDomains: ["a.com", "mine.com"], sendOut: { outboundRecipients: [] } }), base, stored);
    expect(edited.emailControl.internalDomains).toEqual(["a.com", "mine.com"]);
    expect(edited.emailControl.sendOut).toEqual({ outboundRecipients: ["x@y.com"] });

    const untouched = adoptStoredVersion(cfg({ internalDomains: ["a.com"], sendOut: { outboundRecipients: [] }, replyReview: { x: 1 } }), base, stored);
    expect(untouched.emailControl.internalDomains).toEqual(["a.com", "stored.com"]);
  });
});

describe("adoptStoredVersion", () => {
  const cfg = (host: string, lists: string, name = "n") => ({
    name,
    platformConfig: { host, senderAllowlist: lists } as Record<string, string>,
  });

  it("takes every stored field, so another editor's change is not written back from an old snapshot", () => {
    const merged = adoptStoredVersion(cfg("old", "a@x.com"), cfg("old", "a@x.com"), cfg("theirs", "b@x.com", "renamed"));
    expect(merged).toEqual(cfg("theirs", "b@x.com", "renamed"));
  });

  it("keeps a field the user edited on this page, and still takes the stored lists", () => {
    const merged = adoptStoredVersion(cfg("old", "a@x.com", "mine"), cfg("old", "a@x.com", "n"), cfg("old", "b@x.com", "n"));
    expect(merged).toEqual(cfg("old", "b@x.com", "mine"));
  });

  it("keeps an edited platform key but never a stale sender list", () => {
    const merged = adoptStoredVersion(cfg("mine", "a@x.com"), cfg("old", "a@x.com"), cfg("old", "b@x.com"));
    expect(merged.platformConfig).toEqual({ host: "mine", senderAllowlist: "b@x.com" });
  });

  it("keeps a field the user cleared on this page cleared, instead of bringing the stored value back", () => {
    const base = { name: "n", platformConfig: { host: "old", folder: "INBOX", senderAllowlist: "a@x.com" } as Record<string, string> };
    const draft = { name: "n", platformConfig: { host: "old", senderAllowlist: "a@x.com" } as Record<string, string> };
    const stored = { name: "n", platformConfig: { host: "old", folder: "INBOX", senderAllowlist: "b@x.com" } as Record<string, string> };
    expect(adoptStoredVersion(draft, base, stored).platformConfig).toEqual({ host: "old", senderAllowlist: "b@x.com" });
  });
});

describe("adoptStoredVersion removed fields", () => {
  type Mail = { name?: string; emailControl?: Record<string, unknown>; platformConfig: Record<string, string> };
  it("keeps a field the user removed out of the merge instead of bringing the stored one back", () => {
    const base: Mail = { name: "n", emailControl: { smime: { sign: "required", connection: "a" } }, platformConfig: {} };
    const draft: Mail = { name: "n", platformConfig: {} };
    const stored: Mail = { name: "n", emailControl: { smime: { sign: "required", connection: "a" } }, platformConfig: {} };
    const merged = adoptStoredVersion(draft, base, stored);
    expect("emailControl" in merged).toBe(false);
  });
  it("still restores the stored sender roles when the S/MIME reset removed the whole control", () => {
    const base: Mail = { emailControl: { smime: { connection: "a" } }, platformConfig: {} };
    const draft: Mail = { platformConfig: {} };
    const stored: Mail = { emailControl: { smime: { connection: "a" }, senderRoles: [{ role: "r" }], rolePolicies: { r: { tools: [] } } }, platformConfig: {} };
    expect(adoptStoredVersion(draft, base, stored).emailControl).toEqual({ senderRoles: [{ role: "r" }], rolePolicies: { r: { tools: [] } } });
  });
  it("takes a field the user did not touch from the store, also one the base lacked", () => {
    const base: Mail = { platformConfig: {} };
    const draft: Mail = { platformConfig: {} };
    const stored: Mail = { name: "renamed", emailControl: { smime: { connection: "a" } }, platformConfig: {} };
    expect(adoptStoredVersion(draft, base, stored)).toEqual(stored);
  });
});

describe("adoptStoredVersion emailControl", () => {
  type Mail = { emailControl?: Record<string, unknown>; platformConfig: Record<string, string> };
  it("keeps the stored sender roles while preserving an independent S/MIME edit", () => {
    const base: Mail = { emailControl: { smime: { connection: "a" }, senderRoles: [{ role: "r" }], rolePolicies: { r: { tools: ["kb_search"] } } }, platformConfig: {} };
    const draft: Mail = { emailControl: { ...base.emailControl, smime: { connection: "b" } }, platformConfig: {} };
    const stored: Mail = { emailControl: { smime: { connection: "a" }, senderRoles: [{ role: "r" }], rolePolicies: { r: { tools: [] } } }, platformConfig: {} };
    const merged = adoptStoredVersion(draft, base, stored);
    expect(merged.emailControl).toEqual({ smime: { connection: "b" }, senderRoles: [{ role: "r" }], rolePolicies: { r: { tools: [] } } });
  });
  it("restores the stored sender roles when the S/MIME reset left the draft control null", () => {
    type Nullable = { emailControl?: Record<string, unknown> | null; platformConfig: Record<string, string> };
    const base: Nullable = { emailControl: { smime: { connection: "a" } }, platformConfig: {} };
    const draft: Nullable = { emailControl: null, platformConfig: {} };
    const stored: Nullable = { emailControl: { smime: { connection: "a" }, senderRoles: [{ role: "r" }], rolePolicies: { r: { tools: [] } } }, platformConfig: {} };
    const merged = adoptStoredVersion(draft, base, stored);
    expect(merged.emailControl).toEqual({ senderRoles: [{ role: "r" }], rolePolicies: { r: { tools: [] } } });
  });
});

describe("adoptStoredVersion routing", () => {
  type Routed = { targets: { name: string }[]; defaultTargetName: string; platformConfig: Record<string, string> };
  const routed = (names: string[], def: string): Routed => ({ targets: names.map((name) => ({ name })), defaultTargetName: def, platformConfig: {} });

  it("keeps the user's targets and default together, so the default is always among the targets", () => {
    // The user made B the default; the stored version removed B.
    const merged = adoptStoredVersion(routed(["A", "B"], "B"), routed(["A", "B"], "A"), routed(["A"], "A"));
    expect(merged.defaultTargetName).toBe("B");
    expect(merged.targets.map((t) => t.name)).toContain("B");
  });

  it("takes the stored targets and default together when the user did not touch the routing", () => {
    const merged = adoptStoredVersion(routed(["A", "B"], "A"), routed(["A", "B"], "A"), routed(["A"], "A"));
    expect(merged.targets.map((t) => t.name)).toEqual(["A"]);
    expect(merged.defaultTargetName).toBe("A");
  });
});

describe("adoptStoredVersion routing", () => {
  type Routed = { targets: { name: string }[]; defaultTargetName: string; platformConfig: Record<string, string> };
  const routed = (names: string[], def: string): Routed => ({ targets: names.map((name) => ({ name })), defaultTargetName: def, platformConfig: {} });

  it("keeps the user's targets and default together, so the default is always among the targets", () => {
    // The user made B the default; the stored version removed B.
    const merged = adoptStoredVersion(routed(["A", "B"], "B"), routed(["A", "B"], "A"), routed(["A"], "A"));
    expect(merged.defaultTargetName).toBe("B");
    expect(merged.targets.map((t) => t.name)).toContain("B");
  });

  it("takes the stored targets and default together when the user did not touch the routing", () => {
    const merged = adoptStoredVersion(routed(["A", "B"], "A"), routed(["A", "B"], "A"), routed(["A"], "A"));
    expect(merged.targets.map((t) => t.name)).toEqual(["A"]);
    expect(merged.defaultTargetName).toBe("A");
  });
});

describe("adoptStoredVersion — a channel type switched away from email", () => {
  it("does not restore the stored emailControl into the non-email draft", () => {
    const base = { name: "n", channelType: "email", platformConfig: {} as Record<string, string>, emailControl: { senderRoles: [{ role: "a" }] } };
    const draft = { name: "n", channelType: "slack", platformConfig: {} as Record<string, string> };
    const stored = { ...base, emailControl: { senderRoles: [{ role: "a" }, { role: "b" }] } };

    const merged = adoptStoredVersion(draft, base, stored) as unknown as Record<string, unknown>;

    expect(merged).not.toHaveProperty("emailControl");
  });
});
