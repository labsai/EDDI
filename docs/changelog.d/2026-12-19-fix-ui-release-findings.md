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
