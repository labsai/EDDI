## ✨ feat(email): sender roles — it matters who sent the mail, and a role only ever narrows (2026-11-22)

**Repo:** EDDI (`feat/email-sender-roles`) — phase C5 of the email channel v3 control plan (§4, §9, §12).

**Base.** Branched from `fix/inbound-mail-slack-hardening` (#1394: DKIM passes bound to signed headers, replay
protection by signature), with three merges: `feat/email-sender-lists` (#1498, C1: the taint, the escalation guard,
the targeted-edit pattern), `feat/email-addressing` (#1496, v2 phase 3: per-target `allowedSenders`, which roles sit
on top of), and `fix/email-guard-start-paths` (the C1 follow-up with `TaintedRequestFilter`). C4 (the approval gate)
was not merged: it exists only as unpushed local work.

### What changed and why

**`emailControl`, a typed object (§4).** `ChannelIntegrationConfiguration.emailControl` holds the new settings next
to `platformConfig` (maps and ordered lists cannot live in the flat string map). Both datastores persist it with the
document; `ChannelIntegrationStoreEmailControl{Mongo,Postgres}ContainerTest` round-trip it, versions included.
Validation (`EmailSenderRoles.validate`) runs on every save and on the targeted edit; `emailControl` on any other
channel type is a `400`.

**Roles (§9.1).** `senderRoles` is an ordered list of `{role, senders}` (first match wins); `rolePolicies` maps a role
to `{targets, tools, maxTurnsPerSenderPerDay, approvalPolicy, sendOut}`. `EmailSenderRoleResolver` decides the role
once per mail in `EmailInboundProcessor`, after the sender lists, `requireAuthentication` and replay protection, from
the sender of the signed view:

- an unauthenticated mail (anything but an aligned pass) is `anonymous` **before** any pattern is looked at — a
  forged `From` never earns a role — and never gets a tool;
- an authenticated sender no entry names is `default` (today's behaviour); without any roles nothing changes;
- a role without a policy refuses the mail (`blocked:role_without_policy`): fail closed.

**Only narrowing, by construction.** Save refuses a widening policy, and the runtime intersects again:
`targets` is checked *in addition to* the target's `allowedSenders` (`blocked:role_target_not_allowed`, never a
reroute; a continuation is judged by its owner agent), the cap is the lower of the role's and the integration's, and
`tools` is a **ceiling** (`TurnToolCeiling`). The ceiling rides like the C1 taint: in the reserved context key
`emailToolCeiling` of the conversation start and every mail turn, stored on the conversation memory
(`toolCeiling`, only ever intersected), bound as a fourth component of `ResolutionPrincipal` and inherited by every
conversation a turn starts, carried in a dead-letter record for its replay. It is enforced in `ToolExecutionService`
(every LLM tool source, the HITL resume loop, `mcpcalls`) and in `ApiCallsTask` for rule-driven `httpcalls`. A role
with `tools` cannot reach a GROUP target, whose members use their own tools. The turn sees `mail.senderRole`, for
prompts only.

**Editing (REST and MCP parity).** `GET`/`PUT /channelstore/channels/{id}/email-roles` and the MCP tools
`list_email_roles` / `update_email_roles` (133 tools): `expectedVersion` (409 with the current roles), a new version
through the ordinary save, one `EMAIL_SENDER_ROLES_CHANGED` audit entry, best effort (role names only, reason scrubbed of
addresses). A whole-document save that leaves `emailControl` out while the stored version has roles is refused, so a
client that does not know the field cannot drop them silently.

**Guards.** `update_email_roles` was already on `EscalationGuard.GUARDED_TOOLS`, and `channelstore/channels/**`
covers the new path for `ApiCallExecutor`, `OutboundHttp` and `TaintedRequestFilter`; tests now pin both.

**Manager, operator, docs.** The email integration page shows the roles under the sender lists, with the trust note
and a JSON editor applied on its own (11 locales). The operator reads the roles (`GET .../email-roles`) and its
prompt explains them; the `PUT` stays off its allow-list, because `planning/operator-write-scope-plan.md` allows
exactly one channelstore write. Operator revision 86. `docs/email-integration.md` "Sender roles", `docs/mcp-server.md`,
the `eddi-admin` skill, tool counts, the OpenAPI operations snapshot (edited by hand: the refresh needs a live
instance).

### Design decisions

- **Settings of phases that have not shipped are refused, not ignored.** `approvalPolicy` accepts only `none` (C4's
  gate is not in this tree) and `sendOut` only `false` (C6). `anonymous` means "no tools" until C4's `readOnlyTools`
  exists.
- **The tool ceiling is sticky per conversation**, like the taint: a later mail can narrow it, never widen it. Widening
  a role's tools applies to new conversations.
- **Tools are matched by the exact name the model calls**; rule-driven `httpcalls` by call name.

### Review fixes

- **Policies alone activate roles** (`EmailControl.isActive`): a lone `default`/`anonymous` policy was accepted and then
  ignored, so every sender got every target and tool. Resolver, the `ROLES_DROPPED` save guard and the Manager summary
  now use the same test.
- **The ceiling at async hops.** A follow-up check-back carries it in the schedule's metadata into its fire, both
  conversation strategies. Group discussions, team handoffs, backlog tasks (and the cadences that work them) and
  EDDI's own MCP tools that start work over the API cannot carry it, so those tools
  (`TurnToolCeiling.SPAWNING_TOOLS`) are refused under any ceiling, even when a role names them.
- **Hidden tools:** the model is offered only the permitted tools; LAZY loading is off under a ceiling, so
  `discover_tools` needs no exemption and advertises nothing hidden.
- **`mcpcalls`:** an escalation-guard or ceiling refusal is a failure, no longer a stored response with `postResponse`.
- **Groups:** a role with `tools` is refused at save when it reaches any GROUP target, `["*"]` and absent targets
  included.
- **Audit:** a changed policy records which fields changed (`policy~:customer[targets,tools,cap]`).
- **Manager:** the roles editor is offered to editors only; switching a draft away from email drops `emailControl`.
- **Not changed:** "an anonymous continuation strips a conversation's tools" does not occur — conversation mode
  requires authentication, and thread correlation binds authenticated senders only; a test pins it.
- **Deviation:** `anonymous` gets no tools (and, with roles active, no GROUP target) until C4 adds `readOnlyTools`.

### Verification

Unit tests (JUnit 5 + Mockito) for the validation, the resolver, the processor (forged `From`, unauthenticated
mail, replay, target and cap narrowing, groups), the REST and MCP edits, the redacted read, the ceiling through
`startConversation`, delegation and `say` (`ConversationServiceToolCeiling{Start,Say}Test`), `ToolExecutionService`
and `ApiCallsTask`; container round trips on MongoDB and PostgreSQL. Each security link was mutation-checked one
mutant at a time (a forged `From` gets the role, a role widens a target's rules or cap, unauthenticated mail
inherits a role, a replayed mail reuses one, a tainted turn edits roles by tool or path, the ceiling is not
enforced or not stored): every mutant fails a test that names it. The review fixes were checked the same way: policies
alone ignored, the follow-up dropping the ceiling at booking or at fire, and spawning tools allowed under a ceiling are
each killed by their own test; a mutant letting thread correlation admit unauthenticated mail is caught by the existing
`unauthenticatedAnonymous` test (the user-id binding blocks it on its own as well).

### What's next

- The approval gate has shipped per target (#1519); a role-level `approvalPolicy` stays `none` only, and
  `anonymous`'s `readOnlyTools` is a follow-up decision. C6 for `sendOut`.
- Whether the operator may write roles is a decision for the plan's owner.
- A live run against the test mailbox was not done.

## fix(email): sender roles, review round after #1519 landed (2026-12-10)

**Repo:** EDDI (`feat/email-sender-roles`). The branch merged `origin/main` (which now holds the squash of #1519, the
approval gate, together with the sender-list, addressing and guard work this branch was stacked on) and keeps main's
gate semantics; sender roles sit on top. `emailControl` now carries both `smime` (main) and `senderRoles` /
`rolePolicies` (this branch), and the roles edit leaves `smime` as stored.

- **A role cannot be widened by how a target or a policy is spelt.** Two targets whose names differ only in case or
  padding, two policy keys that differ only in padding (the later one used to replace the first, so a `tools: []`
  ceiling could vanish), and `"*"` mixed with named targets are refused on save. An oversized sender list of a role
  stops being scanned once refused. A change of precedence is recorded in the audit diff also when the same edit adds
  or removes a role.
- **One target must admit both the sender and the role** for a continued conversation: two targets of one agent, the
  first admitting the sender only and the second the role only, grant neither.
- **The tool ceiling follows into more places.** `followup_with_member` and `continue_group_discussion` are refused
  under any ceiling (they run group members with their own tools); under a ceiling an httpcall whose resolved request
  starts or runs a conversation (`/agents/{id}/start`, `/agents/{conversationId}`, `/groups/{id}/conversations…`,
  `/a2a/…`) and any A2A delegation are refused, because only the origin taint crosses an HTTP hop.
- **`update_email_roles` parses strictly** (the configuration parser, a JSON object only): a misspelt field such as
  `rolePolices` is an error instead of an empty replacement that removed every role.
- **A mail's turn cannot change a team budget cap:** `adjust_team_budget`, `transfer_team_budget` and
  `PUT /groupstore/groups/{id}/budget/**` are on the escalation guard's lists.
- **Manager:** the sender-roles editor sends the version its draft was started from, so a refresh that loads a newer
  version produces a 409 instead of overwriting another admin's change. The hints and docs say the anonymous
  no-tools guarantee holds once roles are active.
- **Review round:** the tool ceiling also refuses `POST /agents/{id}/stream`, `/resume/stream` and `/rerun`; a check-back's booked ceiling survives a schedule edit that replaces `metadata`; a queued turn under a ceiling whose refresh of the current conversation fails is answered busy instead of running on the wider ceiling it was submitted with; a padded GROUP target name is found by the role validation; the Manager editor rejects unknown keys, locks while Apply is pending, warns on leaving with unsaved role edits, and keeps the stored roles when it adopts a newer version after an S/MIME edit.
- **Operator:** revision 104 (the roles read endpoint is in its allow-list; no prompt text added, the docs page "email-integration" covers roles; the fingerprint is refreshed from CI).

Not changed here, because the code is not this branch's: the sender-list audit and descriptor behaviour, the Postgres
ledger index, the group `origin` schema version and the `SenderAuthenticator` retry handling belong to the work that
#1519 and its predecessors already merged.

The sender-role adoption now restores the stored roles even when the S/MIME reset leaves the draft control null, and the email-roles test mock keeps roles and version per integration across a save.

Follow-up: a turn under a tool ceiling whose stored revision cannot be read is refused (answered busy) like one whose reload fails; a turn the conversation skipped releases its mail for a backed-off retry (up to the attempt limit) instead of closing it DONE; the email-roles test mock answers 409 to a stale `expectedVersion` and keeps the accepted roles.

Review follow-up: any non-null tool ceiling (an empty one included) keeps failing closed when the stored revision cannot be read, since its staleness could widen access; only a turn refused before it ran (a `CEILING_REFRESH_FAILED` skip) releases its mail for a retry, while other skips, such as a lease loss after an allowed POST, settle as before so the POST is never repeated.

Review follow-up: saving sender roles (the targeted role edit and an ordinary channel save) keeps the held-mail settings `emailControl.onRefused` and `review` instead of dropping them; `update_email_roles` refuses a `roles` payload carrying any field other than `senderRoles` and `rolePolicies`; the channel GET mock returns the roles a role PUT wrote.

Review follow-up: the strict configuration parser rejects content after the first JSON value (`{} {...}` no longer parses as `{}` and clears every role); a target named `*` is refused while roles are configured; an explicit group target in the `anonymous` policy is refused; the target-name collision check runs only when roles or policies are present, so other saves keep working; `EmailControl.copy()` deep-copies role and policy lists; the `update_email_roles` audit entry is described as best effort.

Review follow-up: a whole-document save that drops every sender assignment is refused even when a `default` policy remains (unless it is the targeted role edit), since the former roles' senders would fall back to that policy; a scheduled fire refused with `CEILING_REFRESH_FAILED` is recorded FAILED and retried instead of SKIPPED; the Manager shows a role without a policy as blocked, blocks a channel Save while the roles editor holds unapplied edits, and keeps the target-specific `allowedSenders` restriction in the "no roles" message (all 11 locales); `docs/email-integration.md` says every node must run this version before roles are configured (an older node ignores them and drops a conversation's stored ceiling; no schema bump can stop an older node on an ordinary turn).
