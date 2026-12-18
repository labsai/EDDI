## ✨ feat(email): the policy summary in plain words and its `read_email_policy` tool (2026-12-17)

**Repo:** EDDI (`feat/email-policy-summary`) — the last piece of phase C7 of the email channel v3 control plan (§11),
built on top of `feat/email-mail-control`.

### What changed and why

- **One derivation, three readers.** [`EmailPolicySummary`](../../src/main/java/ai/labs/eddi/configs/channels/model/EmailPolicySummary.java)
  turns one stored version of an email integration into a resolved view and a short summary: who may write (allowlist,
  blocklist, held or dropped mail from unknown and unauthenticated senders), each sender role (reach, tool ceiling,
  cap, the approval it meets, send-out), each target (`approvalPolicy`, `readOnlyTools`, `allowedSenders`,
  `sendOutTarget`), reply review and send-out. It is a pure function of the stored document, read through the same
  resolvers the gate uses (`EmailChannelSettings.from`, `ChannelTarget.effectiveApprovalPolicy`, `EmailSendOut.of`), so
  the summary cannot describe a policy the runtime does not enforce. Nothing is stored and no model is involved.
- **REST and MCP.** `GET /channelstore/channels/{id}/email-policy` (view access, like the roles and send-out reads) and
  the MCP tool `read_email_policy` (author tier, read-only, not guarded against email-started turns, like
  `list_email_roles`) answer `{version, mode, emailControl, effective, targets, summary}`. MCP tools: 137 → 138.
- **Manager.** A read-only **Policy summary** section opens the Mail control tab (first in `MAIL_CONTROL_SECTIONS`),
  grouped as who may write, roles, targets, replies and send-out, in all 11 locales. It reads the current stored
  version, not the version the page shows; a sibling section's save refreshes it, and it says it describes the stored
  version, not unapplied edits.
- **Operator** (revision 130): `GET …/email-policy` on the allow-list, and the Mail control sentence in the prompt
  names it. The `eddi-admin` skill tells an MCP client to answer "who can do what by mail" from `read_email_policy`.
- **Docs:** [`email-integration.md`](../email-integration.md#policy-summary) (new section, parity table row),
  [`mcp-server.md`](../mcp-server.md) (tool row, Author tier, count).

### Design decisions

- **Structured statements, not an English string.** Each statement carries a stable `code`
  (`roles.reachOnly`), its `params` and its English `text`. The Manager renders the code through its locale files
  (`mailControl.policy.statement.*`) and falls back to `text` for a code it does not know; MCP clients and the operator,
  which have no locale files, read `text`. Names (roles, targets, tools) are data and never translated; lists stay
  lists so the Manager joins them with `Intl.ListFormat`; no param is called `count`, so no plural rules apply.
  A backend test scans the generator for every code and fails if `en.json` lacks one.
- **Approval stays per target.** A role's approval is derived from the targets it reaches; when those differ, the
  role's statement says it depends on the target rather than collapsing to one answer.
- **Stated where the docs are easy to misread:** `default` without a policy is unrestricted; `anonymous` appears only
  when unauthenticated mail runs, and never gets tools once roles are active; "unknown senders are held" only with a
  non-empty allowlist; send-out is reachable per role only as the runtime grants it (a role with `sendOut: true` that
  reaches a send-out AGENT target and has `sendMail` within its tool ceiling), otherwise "on but unreachable"; a role
  under a tool ceiling (always `anonymous`) never reaches a GROUP target; `firstContact` holds every anonymous mail;
  released held mail runs anonymously with only the target's `readOnlyTools`, so those are named also on a `none`
  target; a send-out recipient's answer is admitted from outside the allowlist, and the summary says so.

### Not done

- The operator prompt lineage was not regenerated: it covers revision 129 already, which is what
  `prompt-lineage.test.ts` requires for 130.

**Review follow-up (2026-12-18).** The summary adds `senders.heldUnlessUnauthenticated` when unknown senders are held but unauthenticated mail is dropped (a mail failing both is dropped, so nothing is held); the approval editor identifies a target by name, type and agent; and an adopted new version keeps the stored approval fields of targets the store already holds.

The second review round added: the summary reports a reachable group as an ungated path, leaves anonymous mail out of targets with `allowedSenders`, describes the release path of unauthenticated mail held for an unknown sender, keeps reply handling for earlier send-outs when no role may send, and no longer rounds a fractional reply window to `P0D`; the page keeps its Mail control tab (and queued sender entries) mounted across a type switch, keeps the last known access while descriptors reload, and matches the email type case-insensitively.
