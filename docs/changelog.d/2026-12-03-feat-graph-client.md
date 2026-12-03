## ✨ feat(microsoft): a shared Microsoft Graph client (2026-12-03)

**Repo:** EDDI (`feat/graph-mail-transport`) — §7.1 of the Discord / Teams / Microsoft 365 integrations plan. The first
user is the Graph mail transport; SharePoint (S1) and Teams files (T4) reuse it.

### What changed and why

**`GraphClient`** ([`integrations/microsoft/graph`](../../src/main/java/ai/labs/eddi/integrations/microsoft/graph/GraphClient.java)) —
a small Microsoft Graph client over `OutboundHttp`, no Graph SDK. It is its own commit so the SharePoint (S1) and
Teams-files (T4) work can take it alone; it imports nothing from the email code.

- **One host.** Every call goes to `eddi.microsoft.graph.base-url` (default `https://graph.microsoft.com/v1.0`; a
  national cloud changes it). An absolute link Graph returns (`@odata.nextLink` / `@odata.deltaLink`) is followed only
  when it is https on that host, same port, no user-info, under that path, and the check runs *before* the
  credential is resolved. Redirects are never followed.
- **Credentials** come from the EDDI connection a `GraphCall` names: app-only calls go through
  `ConnectionResolver.resolveService` with `OAUTH2_CLIENT_CREDENTIALS` only (a client secret, or a certificate via
  `clientAuthMethod: private_key_jwt`); a `perUser` call goes through `resolve` with the turn's principal. Those are
  the three credential modes; §7.1 names two types, and the certificate is the second form of the first.
- **Throttling.** `429`/`503` are retried after `Retry-After` (delay-seconds or an HTTP date), never earlier, within
  `eddi.microsoft.graph.max-retries` (2) and `eddi.microsoft.graph.max-retry-wait` (30 s); past that a typed
  `GraphException(THROTTLED)` carries the wait. A timeout is never retried.
- **Concurrency per key** (a mailbox): `eddi.microsoft.graph.max-concurrent-per-key` (3) permits, under Graph's 4 per
  app per mailbox. **Per node, not cluster-wide** as the plan asks: a mailbox is polled only on the node holding its
  poll claim, but replies from other nodes add to it, and Graph's own `429` is the backstop. An approximation, named
  as such in the docs.
- **`Accept`**: `application/json` on JSON calls, `*/*` on `getBytes` (a MIME `$value` or a file is not JSON); a call
  that names its own `Accept` keeps it.
- **Decorated `User-Agent`** `ISV|<company>|EDDI/<version>` (`eddi.microsoft.graph.user-agent-company`).
- **Typed errors:** `CREDENTIAL`, `POLICY`, `UNAUTHORIZED`, `FORBIDDEN`, `NOT_FOUND`, `CURSOR_INVALID` (410 or a
  `resyncRequired` / `syncStateNotFound` code), `THROTTLED`, `TOO_LARGE`, `BAD_REQUEST`, `SERVER`, `TRANSPORT`. Messages
  never carry a token or a link's query.
- Metrics `eddi.microsoft.graph.requests{operation,outcome}` and `eddi.microsoft.graph.throttled{operation}`, on the
  Full Metrics dashboard's Integrations row.

### Tests

`GraphClientTest`: link validation before any credential is resolved, the three credential paths, `Retry-After`
(seconds and HTTP date), the retry budget, the per-key limit, and the error mapping.
