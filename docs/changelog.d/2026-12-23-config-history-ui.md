## ✨ feat(config-changes): read a configuration's change history (2026-12-23)

**Repo:** EDDI (`feat/config-history-ui`)

### What changed and why

EDDI records every configuration change, but the rows could only be read in the database.

- **`GET /{store}/{collection}/{id}/changes?index=&limit=`** on every configuration store, one default method on `IRestVersionInfo`. Newest first, bounded by the shared page limits, `eddi-admin` or `eddi-editor`, and at least VIEW on the resource.
- **Redaction as the plan sets it (§8).** VIEW reads kind, time, version, origin and the author's directory name. EDIT also reads the note, client, detail, changeset and the version numbers. Only an administrator reads the raw principal. `redacted` tells "not shown" from "none given".
- **`GET /workspaces` gains `changeNotes`** (`mode`, `maxLength`), so the Manager knows whether to ask for a reason. The plan asks for an existing endpoint, and the Manager already loads this one before it saves anything.

### Design decisions

- One default method instead of sixteen copies. A default method cannot inject, so it looks up `ConfigChangeHistory`, which is marked `@Unremovable`.
- A purged resource (its descriptor gone too) has no owner left to check, so with workspaces enforced only an administrator reads its rows. The legacy-visibility fallback, made for resources older than ownership, does not apply.
- A person the directory does not know is left unnamed for an editor. The raw principal is never the fallback.
- Agent page, with the merge of unsaved edits after a 409: the reason and the edits are kept for the retry, and a save with open conflicts is refused before the reason is checked, so nothing is sent.

- **Manager: Change history** on the agent, workflow, configuration, group, channel and connection pages: version, what happened, author, origin, time and reason. It is closed until opened and asks for nothing before that. Versions open from it on the agent, workflow and configuration pages, and not while edits are unsaved. An empty history says that changes are recorded since server version 6.8 (the product named as the brand names it), and a history that starts late says from which version. Reasons are rendered as text only.

- **Manager: reason for a change.** The save bars of agents, workflows and configurations have a reason field that follows the deployment's note mode. One save is one changeset, across the whole cascade. For any other write that a `required` deployment refuses for lack of a reason, a dialog asks for it and the write is sent again; the server refuses before it writes anything, so nothing happens twice. A write the server made on a request's behalf and refused is worded differently and is never sent again. A reason the server refuses (it looks like a credential) can be corrected in the dialog.
- **Workforce: the same dialog**, so creating or changing a team works in `required` mode. The dialog and its strings are in `@eddi/app-kit`; each app names itself in the history. The dialog is loaded at the first refusal, not with the app; if it cannot be loaded, the write fails with the same message as a cancelled one.
- **Manager: signed checkpoints on the audit page**, for administrators: on or off, the newest checkpoint and what it covers, and per sink whether publishing works or why it fails. It reads the existing `GET /auditstore/checkpoints/status`.

### Not done

- The Platform Operator cannot read the history. The plan wants reasons wrapped as untrusted data in everything an LLM reads, and the REST answer does not do that.
- The Platform Operator and the MCP tools send no reason yet; in `required` mode the operator's configuration writes are refused.
- Workforce does not offer a reason in `optional` mode.

**Files:** [`ConfigChangeHistory.java`](../../src/main/java/ai/labs/eddi/configs/changes/ConfigChangeHistory.java), [`IRestVersionInfo.java`](../../src/main/java/ai/labs/eddi/configs/IRestVersionInfo.java), [`config-change-history.md`](../config-change-history.md)

### Review follow-ups

- A resend (for a reason, or after a 401) keeps the workspace chosen when the write was made, not one chosen while the dialog was open.
- A reason covers the writes of the action it was asked for and no other: a click, submit, drop, Enter or shortcut starts a new action; answering this dialog or the vault grant question of a deploy does not. The three-second limit still applies, and a click elsewhere while a wizard is still writing makes it ask again for what follows.
- The paste-text ingest asks for a reason too; it sent its own request and failed with 400 in `required` mode.
- The dialog keeps the deployment's length limit when a later refusal (a credential) names none.
- The history no longer shows an email-shaped principal as the author's name below administrator.
- The checkpoint card says a status it could not refresh is old, and its hint claims no more than [the audit ledger](../audit-ledger.md#checkpoints) does.
- The vault-grant dialog is loaded at the first question, not with the app (about 5 KB off Workforce's first load); only a small host is. If it cannot be loaded, the deployment is cancelled with a message.
- Below administrator the history shows no author name shaped like an email address, a display name included.
- `ConfigChangeView` has a new field, `syntheticActor` (`system` or `anonymous`), so that the Manager no longer takes a person whose directory name reads like one for EDDI itself.
- `GET /{store}/{collection}/{id}/changes` has no JAX-RS default for `limit` any more: the omitted default (20) stays within `eddi.rest.listing.max-limit` where that is set lower.
- The paste-text ingest and the Files upload renew the access token before each attempt, so the resend after the reason question does not go with an expired one.
- The reason dialog starts each queued question empty, and ties the server's refusal to the input for assistive technology until it is edited.
- The compatibility detail reads "Marked compatible with existing conversations": it is the flag of the save, not what running conversations did.
