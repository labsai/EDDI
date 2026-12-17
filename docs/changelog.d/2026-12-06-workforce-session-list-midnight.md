## Workforce UI: session-list test no longer fails just after midnight (2026-12-06)

**Repo / branch:** EDDI, `fix/workforce-session-list-midnight`

**Why:** `main` went red in the `UI Workforce` job on the CI/CD runs for 0aca7f64d2 and a61fa5d350 (jobs 145877959305 and 145880777155). Both ran at about 00:07 UTC. The failing test, "lists pinned chats first and every chat under its date group…" in `ui/workforce/src/components/workforce/__tests__/session-list.test.tsx`, could not find `session-chat-conv3-label` inside `session-group-today`. The Workforce sidebar groups chats by calendar day in local time, using `lastModifiedOn` (`chatSession` in `ui/workforce/src/lib/workforce-sessions.ts`). The shared MSW fixture gives conv3 `lastModifiedOn: Date.now() - 600000`, ten minutes ago. During the first ten minutes after local midnight that falls on the previous day, so conv3 was grouped under "Yesterday" and the test failed.

**What changed:**
- `ui/packages/app-kit/src/test/mocks/handlers.ts`: the conversation descriptors used to be the constant `CONVERSATIONS_MOCK`, evaluated once when the module loaded. They are now built per request by `conversationsMock()`, so they are dated from the clock at the moment of the request, faked or not. The list, search and PATCH handlers call it. The values are unchanged, and the timestamps are still relative to "now".
- `session-list.test.tsx`: fakes only `Date` (`vi.useFakeTimers({ toFake: ["Date"] })`) and pins it to local midday on a fixed date. `setTimeout` and `setInterval` stay real, so MSW, `findBy` and `waitFor` behave as before. Real timers are restored after each test.

**Design decisions:** pinning the clock in the test alone was not enough. The fixture's timestamps were taken from the real clock when the setup file imported the MSW server, before any test ran, so they could not follow a faked clock. Making the fixture lazy fixes that for every test without moving any timestamp. Anchoring the fixture's "today" items to the start of the day was rejected because, early in the day, it would date them in the future.

**Verification:** a temporary setup file faked `Date` to a given local time before the handlers loaded. On unchanged `main`, at 00:05 the grouping test fails with the CI error, and at 23:58 it passes. With the fix, it passes at both times. The full Workforce Vitest suite and the Manager tests that use the conversation handlers pass.
