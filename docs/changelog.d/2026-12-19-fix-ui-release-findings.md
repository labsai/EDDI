## UI release findings: chat history, appearance, secrets, viewer, Stop notice (2026-12-19)

**Repo:** EDDI · **Branch:** `fix/ui-release-findings`

Defects the pre-release UI test of 6.8 found (rt681, UI area), fixed in the Manager, Workforce, the
Chat UI and one backend path.

- **A chat no longer resumes a team member's conversation (F10).** An agent that sat on a team holds
  one conversation per team session, started by the same user. The chat panel's history
  (`getOwnConversationHistory` in `@eddi/app-kit`'s `use-chat.ts`), which "Open Chat" resumes from,
  listed them, so the newest member thread was reopened and the user's next message went into the
  team discussion. It now asks with `excludeGroupMembers=true`, as the Workforce sidebar already did
  ([Workforce guide](../workforce-guide.md) promises that member threads "are not listed as separate
  chats"). The same flag is now on the Platform Operator's history list and its restore-on-mount,
  through a new `excludeGroupMembers` option of `getConversationDescriptors` /
  `useConversationDescriptors`. The Manager's test drawer and Agent Studio use the same `ChatPanel`.
- **The screen-reader announcement keeps `>`, `|` and `#` that are text (F4).** `speakable` in
  `@eddi/conversation`'s `ReplyAnnouncer` removed every `>`, `|` and `#`, so "5 > 3" was announced as
  "5  3" and raw HTML as `<brawhtml</b`. It now drops only line-leading blockquote and heading markers
  and the pipes of a table row (and the table's separator row).
- **A restored chat shows when each message was sent (F12).** A conversation opened from history or
  after a reload stamped every message with the time of the read (`Date.now()` in `use-chat.ts`'s
  `snapshotToMessages` and `@eddi/core`'s `stepsToMessages`), so a chat from 10:17 showed all its
  messages at 11:02. Both now use the step's stored `timestamp` (epoch milliseconds, or an ISO string)
  through the new `stepTimestamp` in `@eddi/core`, falling back to the read time only for a step
  without one.
- **Stop after a failed turn says the message was not saved (F11, backend).** A say turn runs over the
  stored state (the say path never persists `IN_PROGRESS`), so a turn sent after a failed one runs over
  `ERROR`. `ConversationStepRunner.settleCancelledTurn` moved only `READY` / `IN_PROGRESS` to
  `EXECUTION_INTERRUPTED` and left `ERROR` standing, so the chat's Stop verification read the same state
  before and after the cancel and could not confirm the stop until its re-reads ran out (minutes): the
  stopped message sat there with no notice, looking sent. A cancelled turn now records
  `EXECUTION_INTERRUPTED` over `ERROR` too, as the agent-timeout watchdog already did. Still open: a
  turn stopped in a conversation that is already `EXECUTION_INTERRUPTED` (two Stops in a row) has the
  same unprovable read and gets its notice only when the re-reads run out.
- **`GET /` with authentication on redirects to `/welcome` (F3).** The catch-all permission listed the
  root itself (`/,/*`) beside the static-assets permit for `/`; two entries naming the same path must
  both pass, so the bare host answered an empty `401` instead of the branded redirect page. The
  catch-all is now `/*`. `GET`/`HEAD /` is that page and nothing else; any other method on `/` matches
  only the static-assets entry, whose methods exclude it, and is denied. Pre-existing (6.7.1 behaves the
  same).
- **A dedicated `eddi-viewer` no longer polls approvals or lands in a Workforce it cannot load (F2).**
  The shipped realm's `viewer` holds `eddi-viewer` alone. The Manager sidebar polled both
  pending-approvals lists every ten seconds into `403`s, and its workspace switch offered Workforce,
  whose `/catalog/*` reads refuse that role, so the page said "Couldn't load your workspace" and Retry
  could never help. The pending-approvals hooks (`usePendingApprovals`, `useAllGroupPendingApprovals`,
  Workforce's `useWorkforceApprovals`) now ask only for the roles both endpoints admit
  (`approvals.decide`); a new `workforce.use` capability in `roles.ts` (`IRestCatalog`'s roles) hides
  the switch to Workforce, and `WorkforceAccessGate` sends a person without it to the Manager screen
  their role is for, as the welcome chooser already did. The comment that assumed every realm user also
  holds `eddi-user` is corrected. Docs: [Workforce guide](../workforce-guide.md), for administrators.
- **A secret's value can hold line breaks (F6).** Add Secret, Rotate and the vault picker's "Create new
  secret" (which the S/MIME connection form opens) used an `<input type=password>`, which drops every
  line break: a PEM signing certificate pasted there was stored as one line and the email channel
  refused it ("holds no private key"). The new `SecretValueField` (`@eddi/app-kit`) switches to a text
  area when the pasted text holds a line break, keeping it as pasted, and offers a "Multi-line value"
  checkbox; hidden, the text area masks its characters where the browser can; emptying it by hand keeps the text area,
  the host's form reset returns it to a hidden single line. The `secrets.hideValue` /
  `showValue` strings moved from the Manager's locales to `@eddi/app-kit`'s, beside the two new ones.
  Docs: [Connections](../connections.md), S/MIME signing certificate.
- **Texts that said the opposite of what happens (F9).** The Secrets page said secrets are "shared
  across all agents" and that access "is controlled by configuration authorship", and Add Secret said
  agent IDs only help "track" use. Under the default `enforce` mode the list is an access control
  ([Secrets vault](../secrets-vault.md#agent-grants-allowedagents)); all three now say so, in every
  locale. The Discard dialog of a config editor and the workflow page offered "Discard & Leave" though
  discarding stays on the page; it now reads Discard / Keep editing.
- **The parser editor no longer asks for a schema that does not exist (F8).** `IRestParserStore` serves
  no `/jsonSchema`, so the Input Parser step requested `/parserstore/parsers/jsonSchema`, which the
  store read as a parser id and answered `400` on every open. The parser resource type is marked
  `jsonSchema: false`, like test suites. Pre-existing.
- **Every chat shows the agent's `appearance` (F1).** "Name the chat shows" (`appearance.displayName`),
  the accent colour and the starters reached Workforce's Home and the catalog only; the chats named the
  internal agent name (`support-bot-v3`), which also titled untitled chats and the screen reader's
  "X said:".
  - `ChatPanel` (Manager chat, test drawer, Workforce chat) takes the display name and accent from the
    profile it already reads (`useAgentReviewProfile`) for the agent picker and the `ReplyAnnouncer`,
    with the internal name one hover away; the chat store keeps the internal name, which hand-offs record.
  - Workforce names agents through the new `useAgentDisplayNames` (from `GET /catalog/agents`): the
    sidebar's chat list (and so an untitled chat's title and Home's Recent line), its search results, the agent roster and
    the quick switcher. The starters stay on Workforce's Home, where a new chat begins; `ChatPanel`
    offers none.
  - The Chat UI widget fills its `agentAppearanceLayer` seam: the profile's `appearance`
    (`parseAgentAppearance` in `@eddi/core`) is kept as host state, not merged into the config, so it
    ranks below the URL and the embedder (`agentAccent`, `shownAgentName` in `src/api/brand.ts`); its
    starters are offered as buttons until the person has sent something. The avatar is not shown by
    the widget yet, and [Chat UI embedding](../chat-ui-embedding.md) says so, with the precedence.
- **The chat's Streaming toggle shows the agent's choice (F9).** For an agent with
  `conversationControls.streaming: false` it stayed pressed while every turn went out unstreamed; it now
  shows off, cannot be pressed, and says why.
- **Two more misleading screens (F9).** An S/MIME signing certificate's (and a static credential's)
  connection page showed "Advanced → Token endpoint timeout", which only the OAuth token client reads;
  the section is shown for `OAUTH2_*` connections only. The Platform Operator's activation form opened on
  "No credentials" on a deployment with authentication on and then warned that it cannot work; it now
  preselects "Your identity" there. Not changed: the `404`s for `/variablestore/variables/default/platform.operator`
  (no operator yet) and `/connections/mine` (account linking off) are logged by the browser itself for a
  failed request, so they stay until those reads are replaced by an endpoint that answers "none".

**Verified live** on this branch's build (product image `labsai/eddi:rt681` with the build mounted), MongoDB
and PostgreSQL, Keycloak on: as `user`, after a team discussion, Open Chat for a member agent started a
new conversation (the request carried `excludeGroupMembers=true`) instead of resuming the member thread;
the chat showed "Ava Mongo"/"Ava PG" in its accent, announced "Ava … said: hello there 5 > 3", listed
the roster under the display names and showed Streaming off for a `streaming:false` agent. As admin,
pasting a PEM into Add Secret switched to the text area and sent it with its line breaks (`201`). As
`viewer`, 25 s on the Manager sent no pending-approvals request, offered no Workforce, and `/workforce`
went to `/manage/coordinator`. `GET /` answered the redirect page, `POST /` and the stores `401`.
With auth off, a Workforce chat whose previous turn failed (`error500`) showed the "not saved" notice
after Stop on a `linger` turn, on both databases.
With auth off, the Chat UI widget showed the display name, accent, tab title and starters; a starter
was sent and the starters went away. A cancel after a failed turn left `EXECUTION_INTERRUPTED`.

**Tests.** New or extended vitest cases for each UI fix (each failed with the fix reverted), and
`ConversationStepRunnerEndedStateTest#cancelledTurnAfterAFailedTurnIsInterrupted`,
`A2aEndpointPermissionsTest#rootIsTheRedirectPage` (both failed without the fix). Not addressed: the
title search (`/conversationstore/conversations/search`) has no `excludeGroupMembers` filter, so a
titled member conversation could still turn up in sidebar search; after a reload the failed turn's
"Task … failed" reply is not shown (F12's side note).

**Review follow-ups.** A single-line value pasted with a line break around it (a key copied by
triple-click, from a terminal or a password manager) stays one line and loses the break, as the input
always did; only a break inside the text switches to the text area, which keeps it exactly as pasted.
And the widget's `applyAccentColor` clears its CSS variables when there is no accent (or an unsafe
one): returning early kept the first agent's colour on the next target.
