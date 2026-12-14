## 🐛 fix(manager): Manager fixes, and follow-ups to #1390, #1462 and #1470 (2026-12-08)

**Repo:** EDDI (`fix/ui-manager-workforce-chat`)

Corrections across the Manager, and what was still open in the merged pull
requests #1390, #1462 and #1470. Each fix comes with a test, against fixtures that
answer the way the backend does where the shared mock API is more lenient.

### What changed and why

- **MCP Calls configurations can be created again:** both create paths ask for the
  server address the MCP store requires on create
  ([`resource-create.ts`](../../ui/manager/src/lib/resource-create.ts)).
- **Older versions open read-only** on the resource and workflow pages and in Agent
  Studio, which opened the version a workflow step pins (every write to one was a
  409), with a way to the latest; the Studio offers no edit until its version list
  is in. A newer version that appears while edits are open
  leaves them editable, so Save, Discard and the leave warning stay, and the notice
  says to discard; a workflow page opened without a version stays on it rather than
  following a newer one with the edits in hand. Only a save creates a workflow
  version from that page (a rename patches the descriptor in place), and a save
  moves the page to the version it created.
- **The per-type resource list pages** past 100; Add Task's "use existing" searches
  the whole store, and its search box stays while a search that found nothing is
  cleared.
- **Editors:** changing an output item's type keeps only the fields the new type
  declares; decimal cascade thresholds can be typed; Ctrl/Cmd+S commits the focused
  field before it saves; the agent-operations tool toggle no longer switches on
  every built-in tool; user-memory selects offer the backend's recall orders and
  visibilities; an invalid approval timeout blocks Save, the agent-level one and the
  tool-approvals one on the agent page, and a per-task override in the LLM editor,
  which reports through the editor-validity context `main` already has
  (`useReportInvalid` in `@eddi/app-kit`), so the layout's Save and Agent Studio's
  save on switching stage refuse it with the reason; a $0 schedule cost cap is
  refused (the server reads it as no cap).
- **Ctrl/Cmd+S on the agent page acts for the page's own fields only**
  ([`agent-detail.tsx`](../../ui/manager/src/pages/agent-detail.tsx)): pressed in an
  open dialog (inline or portalled) or in the chat drawer's composer, it leaves that
  field's focus alone and does not save the agent behind it. With nothing focused it
  still saves, unless a dialog is open. The config editors already scoped the
  shortcut to their own container.
- **Secrets:** the grant editor sends the grant it loaded as `expectedAllowedAgents`
  and shows the current grant on a 409; before a save that changes the allowed
  hosts it re-reads them and stops when someone changed them meanwhile (the
  backend has no precondition for hosts); keys created from the model and guardrail
  API-key fields are granted to the owning agent.
- **Sharing:** an ownership transfer previews what it reaches before it is
  confirmed; Move to a team sends the team the select shows.
- **Groups and approvals:** switching a Create Group member between Agent and Group
  drops the other kind's id; the approvals inbox reads a group review through
  `approval-status?detail=full`, which approvers may read. `getGroupApprovalStatus`
  in `@eddi/app-kit` is typed per detail level: `"full"` resolves the
  `GroupConversation` the backend serves for it, so the inbox needs no cast.

**Follow-ups to merged pull requests**

- **Review follow-ups.** Cancel in the secret grant editor now also abandons a save that is
  still waiting on the host check, so nothing is written after the operator cancelled. The
  Studio editor stays locked while the shown document is the previous version's placeholder
  (after "Switch to latest"), so an edit is never saved against a newer version's precondition.
  The infinite resource list keeps its previous page only for a search within the same type,
  never under another type's links and actions.
- **#1462, role gating.** `/manage` sends a role that cannot open the dashboard to
  its own home instead of the no-access page; the command palette offers Create
  Agent and Open Chat only to roles that can open them and queries the agent store
  only for a role with `agents.read` (as does the layout's entity-name lookup); the
  group wizard names the moderator refusal once and hides the shared-key form for a
  role without `setup.guided`.
  [`upgrading-from-6.4.md`](../upgrading-from-6.4.md) §2.3 says the Manager reads
  `realm_access.roles` only.
- **#1470, editors.** A templated LLM temperature (`${vars:…}`, `{vars.x}`,
  `{properties.temp}`) saves: `LlmTask` renders parameters as templates, so the
  value cannot be checked in the browser (`isTemplatedValue`). The regex-filter note
  says what the server does: no check on save, a refused deploy
  (`LlmTask.configure` → `validateGuardrails`). The RAG re-embed warning compares
  against the saved configuration, which the layout now hands form editors as
  `meta.saved`, so a trip through the JSON tab no longer silences it.
- **#1390, Agent Health.** Version compare says "no turns" for a side shaped as the
  backend sends it: a version without turns has its count measures (`sessions`,
  `engagedSessions`, `distinctUsers`) at `0` with `n: 0`, not `null`, so
  `compare-dialog.tsx` counts a `0` with `n: 0` as no value, and
  `planning/agent-health-api.md` §11.6 says so. Only that pair means no value: a `0`
  with a sample count, or with no `n` at all, is a measured value, so a side whose
  measures are all real zeros is not reported as having no turns. The overview names
  an agent saved without a name ("Unnamed Agent"; `PortfolioItem.agentName` is
  `string | null`), says when the backend looked at only part of the agents
  (`agentsTruncated`), and lists an agent repeated by the next portfolio page once
  (the cursor is an offset into an order recomputed per page). The rating card's
  label names the lower confidence bound in all 11 locales, as the backend's own
  label does.

### Design decisions

- Keyboard save blurs and refocuses the focused field and saves one task later, so
  every field that commits on blur is covered, not only the tool-approvals ones.
- The per-type resource list stops on a short page, like the agent and workflow
  lists.
- Restoring an older version onto the latest is not offered; it would be a new feature.
- `main`'s editor-validity mechanism (`report(id, reason)`, the layout's
  `blockingReason`, the Studio's `blockedBy`) is the one used for invalid fields;
  Ctrl/Cmd+S commits the focused field first and then saves through the layout's
  own Save.

### Review follow-ups

- The approvals inbox keys a group pause's review by the pause (`pausedAt`) as well
  as the conversation, so a discussion that pauses a second time no longer shows the
  earlier pause's phase under the later pause's verdict.
- The grant editor's conflict notice says the host list was saved, and the grant was
  not, when the refused grant write came after a host change in the same request.

### Known limitations

- The allowed-hosts check in the grant editor compares before it saves, not as part
  of the save: a change made by someone else between the two can still be
  overwritten. Closing that needs an `expectedAllowedHosts` precondition on the
  backend's grant request.
- The RAG re-embed warning is still not shown on the JSON tab (it is a form
  warning; the layout's document checks block Save and are not the place for it),
  and a document ingested in this session is forgotten when the form remounts.
