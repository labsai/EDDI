## 🐛 fix(ui): turns are sent once, failures are classified, the session survives idle tabs (2026-11-18)

**Repo:** EDDI (`fix/ui-turn-failures-and-session`)

### What changed and why

Code review wave 2, section Q (shared client code of the Manager, Workforce and the Chat widget).

- **`Idempotency-Key` on every turn.** The shared conversation controller generates a key once per user submission and
  sends it on `say`, streaming `say` and managed `say`; it keeps it while the submission is unsettled (a refused or
  failed turn, a 408, a dropped connection) so the Retry button or the draft sent again carries the same key and the
  backend runs the turn once or answers from the stored one. A new submission, an edited draft, another conversation
  or a settled turn gets a new key. A replayed `done` is shown as the reply, not as an error.
  Files: `ui/packages/core/src/conversation.ts`, `ui/packages/conversation/src/controller/agent-conversation.ts`,
  `transport.ts`, `ui/packages/app-kit/src/lib/api/chat.ts`, `hooks/use-chat.ts`, the Workforce thread transport.

- **One failure taxonomy in the shared controller** (`turn-failure.ts`): not accepted (the draft comes back, the
  message leaves), accepted-but-outcome-unknown (408, 502, 504, a connection that dropped after the send, a stream
  that ended with nothing: the message stays, the notice says the agent may still be working and a retry carries the
  same key), ended (a 410 or `conversation_ended` is ENDED in every app, the Manager no longer pre-empts it),
  paused (only a 409 after which the conversation reads AWAITING_HUMAN, or `awaiting_approval`; Workforce no longer
  labels every 409 "paused"), failed, and empty. The apps render from `failure.class`. A `done` with no output, a
  stream that ends with zero tokens and a swallowed `task_failed` now show a notice, and a `done` text that is shorter
  than what streamed (and is not the interim-commentary case) says it replaced it. Unknown events and extra fields on
  `done` are ignored; new stream error codes are mapped in one table (`STREAM_CODE_CLASSES`) and the whole error
  payload reaches the host (`failure.payload`). Four new `conversation.*` strings in all eleven locales.
  Files: `ui/packages/conversation/src/controller/turn-failure.ts`, `agent-conversation.ts`, `notices.ts`,
  `ui/packages/app-kit/src/hooks/use-chat.ts`, `ui/workforce/src/pages/workforce/workforce-thread.tsx`.

- **Leaving the page keeps the exchange.** The Workforce member thread reset its controller on unmount, which aborted
  the fetch so the backend discarded the turn. `ParkedControllers` (`@eddi/conversation`) now parks a controller whose
  turn is running for the same 120 s grace the Manager's chat has (`DETACHED_TURN_GRACE_MS`, shared with
  `DETACHED_STREAM_GRACE_MS`); returning within it shows the running turn without re-opening the thread, and the grace
  running out aborts it as before. `useLeaveGuard` asks before the tab is closed or reloaded, only while a turn is in
  flight, in `ChatPanel` (Manager chat, Workforce chat), the Workforce thread and the Chat widget.
  Files: `ui/packages/conversation/src/controller/parked-controllers.ts`, `react/hooks.tsx`,
  `ui/workforce/src/pages/workforce/workforce-thread.tsx`, `ui/packages/app-kit/src/components/chat/chat-panel.tsx`,
  `ui/chat/src/components/ChatWidget.tsx`.

- **One fetch path with token refresh.** The 15 bare `fetch` calls in `@eddi/app-kit` (group streams, attachments,
  secrets, ratings export, branding theme) now use `api.authorizedFetch`: token renewed before the request, one retry
  with a fresh token after a 401 (for the streams before the body is read), then the session-expired banner instead
  of a raw 401. The XMLHttpRequest upload renews the token first and reports a surviving 401 (`api.ensureFreshToken`,
  `api.reportUnauthorized`). `no-raw-fetch.ts` (hosted by the Manager's suite) fails on a new bare `fetch(` in
  app-kit outside a documented allow-list (the client, the reconnecting `BearerEventSource`, the boot probe).

- **Workforce session basics.** A user menu in the Workforce top bar (who is signed in, Logout) on the shared
  `useAuth`; nothing is shown with authentication off. `AuthProvider` (and `AppProviders`) take an `app`: Workforce
  signs out back to `/workforce` instead of landing in the Manager, and its failed-sign-in text no longer says "The
  Manager" (`auth.initFailedBodyWorkforce`, eleven locales). `workforce-threads` in `localStorage` was one key for
  everybody and survived sign-out; it is now `workforce-threads-<principal>`, the person's thread key (and the old unscoped
  one, which is deleted unread) is removed at sign-out. `user-display.ts` and the three menu strings (`auth.logout`,
  `auth.userMenu`, `auth.signedIn`) moved to `@eddi/app-kit` so both apps share them.
  Files: `ui/workforce/src/components/workforce/workforce-user-menu.tsx`, `hooks/use-workforce-threads.ts`,
  `ui/packages/app-kit/src/components/auth/auth-provider.tsx`, `lib/workforce-threads-storage.ts`.

- **Stale caches (I4).** Deleting, duplicating or setting up an agent now also refreshes the chat's deployed-agents
  list and the dashboard counts (`AGENT_MUTATION_INVALIDATIONS`); deleting or starting a conversation refreshes the
  dashboard's recent-conversations card and counts as well as the history (`CONVERSATION_MUTATION_INVALIDATIONS`).
- **`BearerEventSource` (I10).** A new connection ends the previous one (which no longer reconnects on its abort); a
  throwing listener neither skips the other listeners nor leaks the reader, which is released however the read ends; an
  unterminated block is never dispatched when the connection ends; the retry budget refills after the first COMPLETE
  event (a heartbeat comment counts), not after the first bytes, so a server that sends a few bytes and drops is given
  up on instead of retried every five seconds for good. Kept apart from the 403 hunk of `fix/manager-role-gating`.

### Behaviour changes an upgrader will notice

- The three UIs send an `Idempotency-Key` header, but only to their own origin. A Chat UI embedded with an
  `apiBaseUrl` on another origin sends none (exactly the behaviour before this branch) unless the embedder sets
  `idempotencyKeys: true`; the backend must then allow the header. The default `quarkus.http.cors.headers` now lists
  `idempotency-key` and `x-eddi-request-id`; a deployment that overrides that list (`QUARKUS_HTTP_CORS_HEADERS`) must
  keep them if it opts in.
- Workforce thread pointers (`workforce-threads`) are not carried over to the per-user key (the token subject, the
  username as fallback): the old unscoped key is deleted unread, so after the upgrade each advisor thread starts a new
  conversation once (the old conversations stay in the history). Sign-out removes only the signing-out person's
  pointers and that legacy key, not other people's on the same browser profile.
- Signing out of Workforce lands on `/workforce`; the Keycloak client must allow that post-logout redirect (the
  shipped realm uses `/*`).

### Review follow-up (same branch)

- **CORS.** `idempotency-key, x-eddi-request-id` added to `quarkus.http.cors.headers` (`application.properties`);
  `docs/configuration-reference.md` and `docs/conversations.md` updated. No Java test pins the value (CI:
  `CorsExposedHeadersConfigTest` reads the exposed-headers key only).
- **Same-origin only** (`HttpClient.sendsIdempotencyKeys`, `isSameOrigin`; opt-in `HttpClient({idempotencyKeys})`,
  `ChatConfig.idempotencyKeys`). A request that failed with no answer while offline, or cross-origin, is "not sent"
  (draft back); a plain `Error` from client code is "failed", only `TypeError`/status 0 is "outcome unknown".
- **Kept keys.** `SUBMISSION_KEY_MAX_AGE_MS` (540 s, below the backend's 600 s) expires a key; `resume`, `open`,
  `retry`, undo and redo end the pending submission; a send settles only its own submission (overlapping sends).
  A 409 on a retried key whose first attempt still runs keeps the message in every transport.
- **`turn_not_stored`** is its own class (stream code and REST `TURN_NOT_STORED` on 409/422/503/507): the message
  stays, the notice says the reply was not saved, and for 507 or `retryable:false` says to start a new conversation.
  HTTP error bodies (`code`, `retryable`, `reason`) are read for it.
- **The backend's `turn_not_stored` contract** is mapped in one place (`turn-failure.ts`): 507 `TURN_NOT_STORED`
  (`conversation_too_large`) and 422 (`data_rejected`) ran and were not saved, sending again cannot help; 409
  (`conflict`, `fenced`) ran on a stale view, reload and send again; 410 (`conversation_ended`) is ENDED; 503
  (`store_failure`, `outcome_unknown`, or a reason this client does not know) is outcome unknown, the message stays;
  507 `CONVERSATION_TOO_LARGE` (and the stream code `conversation_too_large`) was refused before anything ran: draft
  back, "this conversation is full". With none of these codes nothing changes. Four more `conversation.send.*` strings.
- **Copy.** The unknown-outcome notice no longer promises anything absolute and has a variant for a key past its age.
  "Empty" is not shown for quick-reply-only, button, link, image or input-field turns; "revised" is neutral and not
  shown when the final text is the streamed text without its reasoning block.
- **Workforce.** A failure that arrives while the thread is parked is kept and shown on return; the registry is keyed
  by person and emptied on sign-out (`onSignOut`) or a change of person; a live region announces the thread's
  notices. `BearerEventSource` refills its retry budget only after a real (non-comment) event or 30 s of uptime.
- **Workforce first load.** The top bar's user menu is `React.lazy`, so the dropdown primitives (about 30 KB gz) leave
  the first load. Its 2rem placeholder is mounted only when a menu will render (`useAuth().method !== "none"`): with
  authentication off neither is mounted, so the bar no longer shows a box that appears and vanishes on every load.
  `workforce-topbar.test.tsx` covers both cases.

### Second review round (same branch, 2026-11-28)

- **Idempotency keys.** A clean `done` settles the submission before the post-stream read, so a send of the same
  text after the composer is released gets a new key; a streamed `turn_not_stored` whose outcome is unknown
  (`store_failure`, unknown reason) keeps its key for the retry. The transport says whether the key is actually sent
  (`sendsIdempotencyKeys`); a turn sent without one, and the streamed unknown-outcome notice, use the "look at the
  conversation first" wording instead of promising a deduplicated resend.
- **Controller.** A non-streamed turn that answers nothing gets the same empty-turn notice as a streamed one.
- **Manager.** An `awaiting_approval` frame after part of the reply keeps the reply and raises the pause banner. A
  progress upload answered 401 forces one token refresh and retries once, as `authorizedFetch` does; without a
  refresher nothing is reported. Deleting a conversation refreshes `chatKeys.history`.
- **`BearerEventSource`.** The uptime refill needs bytes on the wire: a 200 that never sends one is cut by the
  inactivity timer after 45 s and no longer resets the budget, so it reaches `onexhausted`.
- **Workforce.** A parked turn still processing keeps the tab-close warning (`ParkedControllers` installs it while
  parked); a parked thread whose conversation ended gets the controller's ENDED handling; A -> B -> A by route adopts
  A's running controller; Retry is hidden for a `turn_not_stored` with `retryable: false`; the live region
  re-announces a repeated notice and one present when it mounts; sent-image preview URLs of a parked thread are
  revoked when the registry disposes of the entry (`onDispose`), not when the page leaves.
- **Workforce, third round (2026-11-29).** The send-failure banner and the init error belong to the thread entry
  they were raised on: moving to another entry clears them during render, before that entry's deferred failure is
  replayed. An adopted entry skips the init reset, so B's banner used to show on A, and its Retry sent B's question
  and attachments to A.
- **Controller, third round (2026-11-29).** Undo and redo keep the pending submission key when the server refuses
  the rewrite with a 409 (the unsettled turn still runs): nothing changed, and dropping the key there let the resend
  after it run the turn a second time. A success, or a failure whose answer was lost, still forgets the key, but only
  while the generation the undo started in is current: a late answer after a resume must not take the new
  generation's pending key.

### Review round: a failure without an answer is "not sent" only when that is established

- `reachOf` no longer calls a response-less cross-origin failure `notReached`. A refused preflight, a response that
  failed its CORS check and a connection dropped after the request went out reject with the same network error, so
  such a turn may be running: it is now `unknownOutcome` (the message stays, and the notice says the agent may still
  be working) instead of being withdrawn and handed back to the composer, where a resend without an Idempotency-Key
  could run it twice. The `crossOrigin()` transport hook that rule read is gone.
- Offline is `notReached` only when the browser was offline when the turn was sent (`TurnContext.offlineAtSend`) and
  still is when it failed; going offline after the send is `unknownOutcome` too.
- Trade-off: an embed whose API host is unreachable or whose CORS is misconfigured now keeps the message with the
  "may still be working" notice rather than returning the draft as not sent.

### Review round: sign-out fences the bearer

- `KeycloakAuthProvider` sets a signed-out fence first thing in `logout()`. From then on its token refresher returns
  false without asking Keycloak, and `syncTokens` no longer calls `api.setAuthToken`. That covers a refresh already
  running, the pre-flight refresh of a request started before sign-out, a forced refresh after a 401 and keycloak's
  expiry timer. Before, any of them could put the bearer back while the provider was still mounted, which lasts until
  the browser has left for the logout endpoint. A request turned away by the fence does not raise the
  "session expired" banner.
- `ApiClient.authorizedFetch` treats `Authorization` as its own: it is read at send time, and removed when the client
  holds none. The attachment, vault, ratings, branding and group calls pass `api.getAuthHeader()` captured before the
  awaited refresh. Once `clearAuthToken()` ran, that copy used to go out anyway.
- Why it matters: the backend verifies the access token locally (a JWT, `quarkus.oidc.application-type=service`), so
  ending the Keycloak session does not revoke it before it expires. A request already on the wire at sign-out still
  completes. It is the user's own call, sent before they signed out, under their own token.
- Tests: `auth-logout-app.test.tsx` ("sign-out fences the bearer") and two cases in `refreshing-fetch.test.ts`.

### Not done

- `Last-Event-ID` for `BearerEventSource` (named in I10): the log and cluster streams do not send event ids.
- The group board's streams (`GroupDiscussion`) have no leave guard or grace of their own.
- Q7 beyond the `localStorage` item (phone chat list, board session scoping, ENDED display in the thread, …).
