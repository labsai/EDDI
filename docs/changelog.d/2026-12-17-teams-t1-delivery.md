## 🐛 fix(teams): no double posts on retry, one delivery deadline, conversation references cleaned up (2026-12-17)

**Repo:** EDDI (`fix/teams-t1-delivery`)

The findings of the local review of the Teams integration (#1588) that the merge left open.

### What changed

- **No retry after the request went out** (`TeamsConnectorClient.failedBeforeSending`). Any `IOException` used to be
  retried, including a read timeout and a connection dropped after sending. A POST to the Bot Connector is not
  idempotent, so the user could see the answer twice. Now only failures that cannot have reached Teams are retried:
  connection refused, unknown host, no route, connect timeout, TLS handshake. The engines sometimes wrap the cause in
  a plain `IOException`, so the check walks the cause chain.
- **One delivery deadline per message** (`DELIVERY_BUDGET`, 60 s). Pacing waits, attempts and backoffs used to add up
  to several minutes under repeated 429s, holding an in-flight slot. A wait that would end past the deadline is no
  longer started, and each attempt's timeout is the shorter of `OutboundHttp.DEFAULT_REQUEST_TIMEOUT` and the time
  left. A `Retry-After` stays a floor: one that does not fit gives up instead of retrying early. The Javadoc said a
  `Retry-After` was honoured "up to 20 s" while the constant was 60 and a test waited 45 s; the constant stays 60 and
  the Javadoc now describes it. An HTTP-date `Retry-After` (RFC 9110) is a floor too; it used to be ignored in
  favour of the 2 s backoff, as was a number too long for a `long`. The token fetch counts against the same budget.
- **Conversation references** (`TeamsActivityHandler.rememberConversation`, `ITeamsConversationReferenceStore`).
  - A row is written only when a field changed, or when it is a day old (`REFERENCE_REFRESH`), instead of on every
    activity. A missing user id never counts as a change, because the store keeps the one it has.
  - Removing the bot deletes every row of the conversation, its channel thread rows included
    (`deleteConversation`). Before, only the row of the conversation id the removal activity carried was deleted. The
    prefix is compared literally: the Mongo regex escapes every non-alphanumeric character, and Postgres uses
    `left(…)` instead of `LIKE`, because Teams ids contain `_`.
  - The key is unchanged (one row per thread in a channel): the HITL branch reads references by thread id.
- **Signing keys** (`TeamsSigningKeys`). A failed 24-hour refresh used to wait another 24 hours (only an unknown key
  id fetched sooner). It is now retried after five minutes. While a scheduled refresh is in flight, callers that
  already hold keys no longer queue on the lock. Callers with no keys, or looking for an unknown key id, still wait
  for the fetch.
- **Docs** (`docs/teams-integration.md`): retry and deadline rules, the reference lifecycle, and a "Known limits"
  section. It covers an accepted activity lost on `identity_unverified` or shutdown, the de-duplication key blocking
  a redelivery, and the per-node pacing and proof caches. These are accepted, not fixed.

### Design decisions

- **No age-based sweep of references.** Writes now happen only on change, and the HITL branch's approval reference is
  never refreshed. A sweep by `updatedAt` would delete live rows, so a channel keeps one row per thread until the bot
  is removed.
- **The per-message budget is 60 s** and applies to each chunk of a long answer, not to the whole answer.
- **Operator: no change.** Nothing an admin configures or asks about changed: no setting, endpoint or default is
  new.

### Tests

- `TeamsConnectorClientTest`: no retry after a read timeout, reset or response timeout; retry for wrapped and unwrapped
  pre-send failures; one budget per activity; shrinking attempt timeout; pacing past the deadline; a `Retry-After`
  past the deadline.
- `TeamsSigningKeysTest` (new): the five-minute retry, holders not waiting, and callers on a cold start waiting.
- `TeamsActivityHandlerTest`: write only on change (each field, the age, a missing date), and bot removal by base id.
- `TeamsConversationReferenceStore{Mongo,Postgres}ContainerTest` (new) run one contract against real databases:
  thread rows go, while another app's rows, prefix look-alikes and wildcard or regex look-alikes stay.

### What's next

Lands independently of the Teams HITL/groups/files/feedback branches. They overlap in `TeamsActivityHandler`,
`TeamsConnectorClient` (groups, feedback) and `docs/teams-integration.md`. Whichever lands second resolves those
conflicts.
