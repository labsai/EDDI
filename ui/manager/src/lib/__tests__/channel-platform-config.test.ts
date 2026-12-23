import { describe, expect, it } from "vitest";
import type { ChannelTarget } from "@/lib/api/channels";
import { platformConfigForType, adoptStoredVersion,
  adoptionConflicts, carriedBaseKeys, emptiesSenderAllowlist } from "@/lib/channel-platform-config";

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

describe("adoptStoredVersion — sender lists on a page seeded from another type", () => {
  it("keeps the lists typed after a switch to email, which only a stored email integration applies on its own", () => {
    const base = { name: "n", channelType: "webhook", platformConfig: {} as Record<string, string> };
    const draft = { name: "n", channelType: "email", platformConfig: { senderAllowlist: "bob@partner.com" } as Record<string, string> };
    expect(adoptStoredVersion(draft, base, base).platformConfig.senderAllowlist).toBe("bob@partner.com");
  });
});

describe("adoptionConflicts", () => {
  const target = (name: string, extra: Partial<ChannelTarget> = {}): ChannelTarget => ({
    name, type: "AGENT", targetId: `agent-${name}`, triggers: [], observeMode: false, observeConfig: null, approvalPolicy: "actions", ...extra,
  });
  const keys = { draftKeys: ["k1", "k2"], baseKeys: ["k1", "k2"] };
  const base = [target("a"), target("b")];

  it("names a target the store dropped and the draft keeps, also when it was renamed in the draft", () => {
    expect(adoptionConflicts([target("a"), { ...target("b"), name: "b2" }], base, [target("a")], keys, true)).toEqual({ removed: ["b2"], replaced: [] });
  });

  it("says nothing when both sides made the same rename, and still takes the stored policy", () => {
    const renamed = [target("a"), { ...target("b"), name: "b2" }];
    const stored = [target("a"), { ...target("b"), name: "b2", approvalPolicy: "everyTurn" as const }];
    expect(adoptionConflicts(renamed, base, stored, keys, true)).toEqual({ removed: [], replaced: [] });
    const config = { name: "n", channelType: "email", platformConfig: {} as Record<string, string> };
    const merged = adoptStoredVersion({ ...config, targets: renamed }, { ...config, targets: base }, { ...config, targets: stored }, keys);
    expect(merged.targets[1]!.approvalPolicy).toBe("everyTurn");
  });

  it("does not take another target's policy for a card renamed to that target's name", () => {
    // a and b use one agent. The user removed b and renamed a to b; the store dropped a and kept b.
    const strict = target("a", { targetId: "shared", approvalPolicy: "everyTurn", allowedSenders: ["bob@x.com"] });
    const loose = target("b", { targetId: "shared", approvalPolicy: "none" });
    const config = { name: "n", channelType: "email", platformConfig: {} as Record<string, string> };
    const draft = [{ ...strict, name: "b" }];
    const identity = { draftKeys: ["k1"], baseKeys: ["k1", "k2"] };
    const merged = adoptStoredVersion({ ...config, targets: draft }, { ...config, targets: [strict, loose] }, { ...config, targets: [loose] }, identity);
    expect(merged.targets).toEqual(draft);
    expect(adoptionConflicts(draft, [strict, loose], [loose], identity, true)).toEqual({ removed: ["b"], replaced: [] });
  });

  it("does not take the policy of a target that got the card's old name meanwhile", () => {
    // Both renamed b to c; the store then renamed a, on the same agent, to b.
    const a = target("a", { targetId: "shared", approvalPolicy: "none" });
    const b = target("b", { targetId: "shared", approvalPolicy: "everyTurn", allowedSenders: ["bob@x.com"] });
    const config = { name: "n", channelType: "email", platformConfig: {} as Record<string, string> };
    const draft = [a, { ...b, name: "c" }];
    const stored = [{ ...a, name: "b" }, { ...b, name: "c" }];
    const merged = adoptStoredVersion({ ...config, targets: draft }, { ...config, targets: [a, b] }, { ...config, targets: stored }, keys);
    expect(merged.targets[1]).toMatchObject({ name: "c", approvalPolicy: "everyTurn", allowedSenders: ["bob@x.com"] });
    expect(adoptionConflicts(draft, [a, b], stored, keys, true)).toEqual({ removed: ["a"], replaced: [] });
  });

  it("does not take another target's policy when both were renamed to the same new name", () => {
    // The user renamed a to c. The store removed a and renamed b, on the same agent, to c.
    const strict = target("a", { targetId: "shared", approvalPolicy: "everyTurn", allowedSenders: ["bob@x.com"] });
    const loose = target("b", { targetId: "shared", approvalPolicy: "none" });
    const config = { name: "n", channelType: "email", platformConfig: {} as Record<string, string> };
    const draft = [{ ...strict, name: "c" }, loose];
    const stored = [{ ...loose, name: "c" }];
    const merged = adoptStoredVersion({ ...config, targets: draft }, { ...config, targets: [strict, loose] }, { ...config, targets: stored }, keys);
    expect(merged.targets[0]).toEqual(draft[0]);
    expect(adoptionConflicts(draft, [strict, loose], stored, keys, true)).toEqual({ removed: ["c", "b"], replaced: [] });
  });

  it("does not take the policy of a target added under the card's new name while the card's own is still stored", () => {
    const strict = target("a", { targetId: "shared", approvalPolicy: "everyTurn" });
    const added = target("c", { targetId: "shared", approvalPolicy: "none" });
    const config = { name: "n", channelType: "email", platformConfig: {} as Record<string, string> };
    const identity = { draftKeys: ["k1"], baseKeys: ["k1"] };
    const draft = [{ ...strict, name: "c" }];
    const merged = adoptStoredVersion({ ...config, targets: draft }, { ...config, targets: [strict] }, { ...config, targets: [strict, added] }, identity);
    expect(merged.targets).toEqual(draft);
    expect(adoptionConflicts(draft, [strict], [strict, added], identity, true)).toEqual({ removed: ["c"], replaced: [] });
  });

  it("takes the policy stored with the same agent change, and names one that replaced the user's", () => {
    const moved = { ...target("b"), targetId: "agent-new" };
    const stored = [target("a"), { ...moved, approvalPolicy: "everyTurn" as const }];
    const config = { name: "n", channelType: "email", platformConfig: {} as Record<string, string> };
    const merge = (draft: ChannelTarget[]) =>
      adoptStoredVersion({ ...config, targets: draft }, { ...config, targets: base }, { ...config, targets: stored }, keys).targets[1]!.approvalPolicy;
    expect(merge([target("a"), moved])).toBe("everyTurn");
    expect(adoptionConflicts([target("a"), moved], base, stored, keys, true)).toEqual({ removed: [], replaced: [] });
    const edited = [target("a"), { ...moved, approvalPolicy: "none" as const }];
    expect(merge(edited)).toBe("everyTurn");
    expect(adoptionConflicts(edited, base, stored, keys, true)).toEqual({ removed: [], replaced: [{ name: "b", fields: ["approvalPolicy"] }] });
  });

  it("keeps a card linked after both sides made the same rename, and gives no key to another target", () => {
    const b2 = { ...target("b"), name: "b2" };
    const draft = { targets: [target("a"), b2], keys: keys.draftKeys };
    expect(carriedBaseKeys(base, keys.baseKeys, [target("a"), b2], () => "new", draft)).toEqual(["k1", "k2"]);
    // The store gave the name b to another target meanwhile: the card is b2, as a save writes it.
    expect(carriedBaseKeys(base, keys.baseKeys, [target("b"), b2], () => "new", draft)).toEqual(["new", "k2"]);
    // A row that was there at the seed keeps its key, also when the draft gave its name to another card.
    expect(carriedBaseKeys(base, keys.baseKeys, base, () => "new", { targets: [{ ...target("a"), name: "b", targetId: "agent-b" }], keys: ["k1"] })).toEqual(["k1", "k2"]);
    // A card added in the draft was never seeded, so a stored target like it is a new one.
    const added = { targets: [...base, target("c")], keys: ["k1", "k2", "k3"] };
    expect(carriedBaseKeys(base, keys.baseKeys, [...base, target("c")], () => "new", added)).toEqual(["k1", "k2", "new"]);
  });

  it("names a target whose approval both sides changed differently, and only that one", () => {
    const draft = [target("a", { approvalPolicy: "everyTurn" }), target("b", { approvalPolicy: "everyTurn" })];
    const stored = [target("a", { approvalPolicy: "none" }), target("b")];
    expect(adoptionConflicts(draft, base, stored, keys, true)).toEqual({ removed: [], replaced: [{ name: "a", fields: ["approvalPolicy"] }] });
    // A draft switched away from email carries no approval: nothing gave way.
    expect(adoptionConflicts(draft, base, stored, keys, false)).toEqual({ removed: [], replaced: [] });
    expect(adoptionConflicts(draft, base, draft, keys, true)).toEqual({ removed: [], replaced: [] });
  });

  it("carries a card's key when a target removed before it shifted it, so its stored policy still wins", () => {
    const [a, b] = [target("a"), target("b")];
    const newKeys = carriedBaseKeys([a, b], ["k1", "k2"], [b], () => "new");
    expect(newKeys).toEqual(["k2"]);
    const draft = { name: "n", channelType: "email", platformConfig: {} as Record<string, string>, targets: [{ ...a, triggers: ["x"] }, b] };
    const stored = { ...draft, targets: [{ ...b, approvalPolicy: "everyTurn" as const }] };
    const merged = adoptStoredVersion(draft, { ...draft, targets: [b] }, stored, { draftKeys: ["k1", "k2"], baseKeys: newKeys });
    expect(merged.targets.map((row) => row.approvalPolicy)).toEqual(["actions", "everyTurn"]);
    expect(carriedBaseKeys([a, a], ["k1", "k2"], [a, a, b], () => "new")).toEqual(["k1", "k2", "new"]);
  });

  it("does not bring back a sender revoked from a target the user did not touch there", () => {
    const row = target("a", { allowedSenders: ["eve@x.com", "bob@x.com"] });
    const config = { name: "n", channelType: "email", platformConfig: {} as Record<string, string>, targets: [row] };
    const stored = { ...config, targets: [{ ...row, allowedSenders: ["bob@x.com"] }] };
    const identity = { draftKeys: ["k1"], baseKeys: ["k1"] };
    const edited = { ...config, targets: [{ ...row, triggers: ["x"] }] };
    expect(adoptStoredVersion(edited, config, stored, identity).targets[0]).toMatchObject({ triggers: ["x"], allowedSenders: ["bob@x.com"] });
    const ownList = { ...config, targets: [{ ...row, allowedSenders: ["amy@x.com"] }] };
    expect(adoptStoredVersion(ownList, config, stored, identity).targets[0]!.allowedSenders).toEqual(["amy@x.com"]);
    // Also when the user gave the card another agent, and when the store lifted the restriction.
    const otherAgent = { ...config, targets: [{ ...row, targetId: "agent9" }] };
    expect(adoptStoredVersion(otherAgent, config, stored, identity).targets[0]).toMatchObject({ targetId: "agent9", allowedSenders: ["bob@x.com"] });
    const lifted = { ...config, targets: [target("a")] };
    expect(adoptStoredVersion(edited, config, lifted, identity).targets[0]).not.toHaveProperty("allowedSenders");
    // An empty list and none are the same rule: clearing a typed entry again is no edit.
    const openBase = { ...config, targets: [{ ...row, allowedSenders: [] }] };
    const cleared = { ...config, targets: [target("a", { triggers: ["x"] })] };
    expect(adoptStoredVersion(cleared, openBase, stored, identity).targets[0]!.allowedSenders).toEqual(["bob@x.com"]);
  });

  it("says nothing about a target added in the draft", () => {
    expect(adoptionConflicts([...base, target("new")], base, base, { ...keys, draftKeys: ["k1", "k2", "k3"] }, true)).toEqual({ removed: [], replaced: [] });
  });
});
