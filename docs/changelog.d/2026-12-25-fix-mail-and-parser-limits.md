## 🛡️ fix(email, ingestion): tighter mail intake and parser limits (2026-12-25)

**Repo:** EDDI (`fix/mail-and-parser-limits`)

### What changed and why

**E-mail channel**

- **Hidden text is looked for in bounded time.** A mail whose style blocks are too elaborate to tell hidden from
  visible text within a few seconds is refused as `parse_error:TOO_COMPLEX`, with a plain explanation in the mail log.
- **Waiting mail no longer hides the mail behind it.** A poll lists on past mail that waits for a limit (at most ten
  listings), and the daily limits count turns by when they started, not by when the mail arrived.
- **A Message-ID belongs to the mail that is proven to carry it.** Mail without an aligned signature over its
  Message-ID gets a ledger row of its own, so it can no longer stand in for the genuine mail with that id. Held mail,
  resubmission and the grace period for DNS failures work on that row.
- **Delivery reports are believed only from whoever can know**: an authenticated mail system of the recipient, the
  mailbox, its SMTP provider or one of the new `trustedBounceDomains`. Any other report suppresses nobody; it shows in
  the mail log and the owner digest, and **Stop mail to this address** (or `POST …/email-suppressions`) acts on it.
- **Mail written to somebody else gets no extra rights.** When the signed `To`/`Cc` does not name the integration, the
  sender role's additional rights are withheld and the mail log says so. New: `acceptedRecipients` names lists and forwarding
  addresses, and `requireSignedRecipient` (off by default) refuses such mail. A reply to EDDI's mail counts as
  addressed only from somebody that mail was sent to.
- **An overall daily limit.** `maxTurnsPerDay` counts all senders together: 1000 by default for a conversation-mode
  mailbox with an empty `senderAllowlist`, otherwise none. Mail beyond it waits; the owners are told.
- The mail log explains these reasons in plain words, in all languages of the Manager.

**Document ingestion**

- **Sitemaps** are limited in URLs, tags and attributes, and a sitemap that was not read to its end is reported as
  incomplete, so no page is removed because of it.
- **JPEGs** are counted with the memory their decoding needs. A progressive JPEG that is too large is refused with the
  way out: save it as a baseline JPEG or make it smaller.
- **Hidden text**: Word text hidden through a style, one-point text in PowerPoint, and more ways to hide HTML
  (named and `hsl()` colours, zero scales) are left out. Ordinary visible text is kept.
- **Page renders**: a render its caller gave up on leaves the waiting queue at once, so the next one is no longer
  refused as busy while nothing is waiting.

### After upgrading

- Nothing has to be configured. On PostgreSQL three columns are added and two indexes are built in the background.
- A conversation mailbox open to any sender that starts more than 1000 turns a day needs `maxTurnsPerDay` set. After
  a start the log names, once, every polled integration that runs on the default.
- If a role such as `owner` is withheld for mail that arrives through a list or BCC, add the list's address to
  `acceptedRecipients`.
- If your mail relay writes delivery reports under a domain of its own, add it to `trustedBounceDomains`.

The Manager loads the Platform Operator's prompt on demand, which keeps every page's first load within its budget.

### Design decisions

- `requireSignedRecipient` is opt-in: BCC, aliases and lists are ordinary ways for mail to arrive.
- Unproven delivery reports are kept visible instead of dropped, since many genuine reports are not signed.

**Files:** [`EmailInboundProcessor.java`](../../src/main/java/ai/labs/eddi/integrations/email/EmailInboundProcessor.java),
[`DeliveryReportProof.java`](../../src/main/java/ai/labs/eddi/integrations/email/reply/DeliveryReportProof.java),
[`HiddenStylesheetRules.java`](../../src/main/java/ai/labs/eddi/modules/ingestion/HiddenStylesheetRules.java),
[`WebCrawler.java`](../../src/main/java/ai/labs/eddi/modules/ingestion/crawl/WebCrawler.java),
[`JpegCoefficients.java`](../../src/main/java/ai/labs/eddi/modules/ingestion/extract/JpegCoefficients.java),
docs: [email integration](../email-integration.md), [RAG](../rag.md)
