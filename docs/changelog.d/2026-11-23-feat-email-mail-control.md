## ✨ feat(manager): the Mail control tab — one place per email integration, every control also over MCP (2026-11-23)

**Repo:** EDDI (`feat/email-mail-control`) — phase C7 of the email channel v3 control plan (§4, §11).

**Base.** Stacked on send-out (C6) on `origin/main`. Held mail, the mail log, S/MIME and the self-test, reply review and the
thread audience already live elsewhere in the Manager; they become sections of the tab through the extension point below.

### What changed and why

- **A second tab on a saved email integration's page.** `channel-detail.tsx` now shows **Settings** (unchanged, the
  whole integration saved with **Save**) and **Mail control** (`?tab=mail-control`, kept in the URL across the
  version moves a section's save causes). The sender-list, sender-role and send-out editors moved out of the
  platform-configuration card into the tab, and the Settings view points there instead. The approval fields and the
  gate keys stay editable in the Settings view as well (saved with the whole integration): those two sections are the
  one deliberate duplication. When the page is on an older version than the current one, the tab says so and offers
  the current version, since the targeted editors always read the current one.
- **Sections from one registry** — `components/channels/mail-control/sections.tsx` (`MAIL_CONTROL_SECTIONS`), each
  entry naming its REST endpoints and the MCP tools that read and change the same thing. Built: sender lists, sender
  roles, approval before acting (each AGENT target's `approvalPolicy`, `readOnlyTools`, `rejectedReply`,
  `sendOutTarget`), send-out, the gate settings (`requireAuthentication`, `maxTurnsPerSenderPerDay`,
  `dailyCostBudgetUsd`, `ownerNotifyAddresses`, and in conversation mode `threadParticipants`,
  `maxRepliesPerThreadPerHour`), and for approvers a link to the approvals page. The comment at the top of the
  registry is the recipe for the sections the other branches bring.
- **Each section applies on its own, with the version it read.** Senders, roles and send-out use their targeted
  endpoints and `expectedVersion`, as before. The approval gate and the gate settings have no targeted endpoint: they
  send the **stored** document (never the page draft) with only their own fields changed, to
  `PUT /channelstore/channels/{id}?version=N`, whose 409 for a stale version is the same guarantee. On a 409 the tab
  says so, reads `GET …/currentversion` and moves the page there. Sending the stored `emailControl` and sender lists
  back unchanged is what keeps such a save clear of the `ROLES_DROPPED` and `confirmOpen` refusals.
- **Access.** A viewer sees every section's values and no control (the sender-list editor gained the `canEdit` it
  lacked: a viewer could queue changes before); nothing is offered before the access answer is in; the waiting
  section is shown to `eddi-admin` and `eddi-approver` only. While the Settings view holds unsaved changes the tab
  applies nothing.
- **`EmailApprovalFields`** moved from the page into `components/channels/email-approval-fields.tsx` with a
  `disabled` mode, used by both the target cards (draft; where a new target gets its policy) and the tab.
- **MCP parity without a new tool**: every control maps to an existing tool (`list_/update_email_senders`,
  `list_/update_email_roles`, `list_/update_email_send_out`, `read_/update_channel_integration`,
  `list_pending_approvals`, `resume_conversation`). No backend change, so `EscalationGuard`, the tool counts and the
  skills are untouched.
- **Platform Operator:** the prompt names the tab and its sections (revision 129); the allow-list is unchanged.
- **Docs:** [`email-integration.md`](../email-integration.md#the-mail-control-tab) gains the tab, its section → REST →
  MCP table and how to add a section. 35 new strings, translated in all 11 locales.

### After the review

- **Edits survive other sections' saves.** The tab is mounted once per integration (no longer per version), the page
  keeps rendering the last loaded document while the next version loads, and the tab stays mounted (hidden) after a
  switch to Settings. While one section's write — or the page's Save — is in flight (`CHANNEL_WRITE_KEY`), the other
  sections are disabled.
- **Unapplied section edits are unsaved changes**: each section reports them, the page's guard covers them, and the tab
  carries a marker.
- **A 409 keeps the edit**: every section re-applies the fields the user changed to the version the reload brings
  (`lib/rebase-draft.ts`, the per-field idea of `adoptStoredVersion`), Apply stays enabled, and a 409 at a version that
  is still current reloads that version instead of dropping the edit.
- **Access**: `eddi-admin` is always offered every control (the base let anyone edit the sender lists; the first cut
  locked admins out when the descriptor was missing); an unknown access shows "checking" or "could not be determined"
  with a retry instead of an empty tab.
- Nits: no `<label for>` without its control for viewers; a box ticked off and on again is not a change; the
  `RedactionMarkerGuard` 400 gets a plain message; focus follows "Open Mail control"; `aria-controls` only for a
  rendered panel; Home/End on the tabs.

### Design decisions

- **No targeted endpoint for the approval gate and the gate settings.** The whole-document PUT already refuses a
  stale version, and `update_channel_integration` already gives MCP parity; a new endpoint (and tool, guard entry,
  operator scope) would have been surface without a new guarantee. Its cost: no `reason` in the audit entry for these
  two sections, and they are still editable in the Settings view too.
- **The approval fields stay in the target cards too.** A target that is not saved yet has no stored document to
  apply against; both places render the same component.

- **Replay on main.** The page's **Save** is refused while a section holds an unapplied edit (main held the sender
entries on the page; the tab now owns them), and the roles editor sends the version an edit started from when the
roles themselves changed meanwhile, so another administrator's change is still answered with a 409.

### Not done

- The plain-words policy summary and its `read_email_policy` tool (plan §11): built on top of this branch, see
  `2026-12-17-email-policy-summary.md`.
- Held mail, the mail log, S/MIME and the sending-health check, reply review, thread audience: not sections of the tab yet.
- The waiting section cannot filter the approvals queue by integration: `GET /agents/pending-approvals` has no such
  parameter on this base. And since the channel store admits `eddi-admin` and `eddi-editor` only, an approver-only
  user cannot open the page at all; the section reaches administrators and editors who also hold `eddi-approver`.
- The approval gate and gate settings save the copy `readChannel` returns, as the page's own **Save** does: for a
  non-admin, a document whose copy came back redacted would be refused by the redaction-marker guard. Not checked
  against a live non-admin account.

### Review follow-up (2026-12-19)

- `adoptStoredVersion` keeps a Settings approval edit (`approvalPolicy`, `readOnlyTools`, `rejectedReply`,
  `sendOutTarget`) that the user made since the baseline when the stored value is still the baseline's; a field both
  sides changed takes the stored value. Stored approval fields are restored only onto an email draft, so a type switch
  no longer makes the next Save send fields the store refuses.
