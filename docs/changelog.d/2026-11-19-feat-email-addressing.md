## Email channel: addressing, @mentions, routing order and per-target senders (2026-11-19)

**Repo:** EDDI · **Branch:** `feat/email-addressing` (stacked on `fix/inbound-mail-slack-hardening`, #1394) · **Plan:** `planning/email-channel-v2-plan.md` §7 (Phase 3, on `docs/email-channel-v3-control-plan`)

**What changed:**

- **`actWhen`** (common key, `always` | `addressed`, default `always`). With `addressed` a mail runs a turn only when it addresses the integration: its `In-Reply-To` is a reply this integration sent, the sender's own text mentions a target, or the mailbox (a plus-address, an alias, a target address) is newly in `To`. Anything else is refused `not_addressed` (ledger reason, metric outcome, audit entry), after the loop guard, sender lists, authentication and replay detection, and before the budgets. New pure class `integrations/email/EmailAddressing`. The Manager preselects `addressed` for new integrations only.
- **`aliases`** (common key, up to 20 addresses): count as the integration's own — mail from them is refused like mail from `address` (loop guard and blocklist), they are other integrations' "own" addresses too, and they must be unique across integrations.
- **Targets**: `ChannelTarget` gains email-only `mentions`, `addresses` and `allowedSenders`, validated and normalised in `RestChannelIntegrationStore` and refused (non-empty) on every other channel type.
- **Strict mention extractor** `engine/mail/MentionExtractor`, separate from `QuoteStripper` (which now only exposes its history markers): reads the head region — down to the first quoted line, attribution, header block (any language: a label followed by an address or a time), separator or signature delimiter, at most 20 non-blank lines and 2,000 characters — and nothing when text and HTML diverge or the HTML was cut at the size limit (a cut can shorten `@financeX` into `@finance`; PR #1496 review).
- **Routing order** (`EmailTargetRouting.route` now returns a `RouteDecision`): target address in `To`, then `Cc`; plus-tag; mention; subject word; default. `mail.addressing` and `mail.route` (`target`, `source`, `alsoAddressed`, and `redirectRefused`) reach the agent's context and the input template.
- **Continuations (F3)**: a mail continuing an existing conversation keeps its owner agent, even when its route is a GROUP target; when it explicitly named another target the context carries `mail.route.redirectRefused` and an INFO line is logged. Its sender is judged by the owner agent's targets only, not by the routed one: the sender passes if any target of that agent admits it (which one started the conversation is not recorded). A plain reply routes to the default target, so judging it by the route refused a partner the agent's own target admits (local review on #1496). Only when no target names the agent any more does the routed target decide. The budgets now run after this check.
- **Per-target `allowedSenders` (F4)**: checked for the routed target of a new conversation, and for the owner agent's targets of a continued one; refused `blocked:target_not_allowed`, never rerouted to the default.
- **Replies never go to an own address**: with `honorReplyTo`, a `Reply-To` naming an alias or a plus-address of the mailbox or an alias is refused `own_address` like the mailbox itself (an alias that is a distribution list would otherwise mail all of its members).
- **Mentions after a no-break space**: an `&nbsp;` in HTML-only mail converts to U+00A0, which `Character.isWhitespace` does not count; `@finance` after it now opens a mention.
- **Mention ends by code point**: the check after a handle read one `char`, so a letter outside the BMP (a surrogate pair) right after `@finance` did not keep it part of a longer word; it now reads code points. The "Threads in conversation mode" section of `email-integration.md` now states the owner-agent rule for continuations, matching "Per-target senders".
- **Thread reply cap (F2)**: `LedgerEntry.threadKey` (`sha256(integrationId + "\n" + threadRoot)`, via the new shared `EmailThreads`) on reply rows, in MongoDB (field + index) and PostgreSQL (`ADD COLUMN IF NOT EXISTS thread_key`, index `(integration_id, thread_key, kind, created_at)`); `maxRepliesPerThreadPerHour` counts the thread across its conversations, and the conversation's own count still applies. Upgrade note in [`upgrading-from-6.5.md`](../upgrading-from-6.5.md#email-maxrepliesperthreadperhour-counts-the-mail-thread).
- Every addressing, routing and `mail` context read uses #1394's signed view (`InboundMail.signedView()`); tests replay a signed mail with an unsigned `To`, `Cc` or `Subject` added.
- `PostgresEmailMessageLedgerUpgradeIT`: a pre-upgrade table without `thread_key` gains the column and its index on first use and keeps its rows. Follow-up: `CREATE INDEX idx_email_ledger_thread` runs without `CONCURRENTLY` at first use and blocks writes on a large ledger while it builds; the mail-log work's late-index helper should take it over.
- Docs: [`email-integration.md`](../email-integration.md) (`aliases` works only for forwarding aliases and lists without `List-Id`/`List-Unsubscribe`/`Precedence: list`, which are refused as loops; Addressing EDDI, Mentions, Routing order, Per-target senders, keys and context tables), [`metrics.md`](../metrics.md). MCP `create_channel_integration` description, Manager (Addressing section, target rules editor, 23 new strings in all 11 locales), Platform Operator prompt (revision 84; the continuation and aliases text updated after the local review).

**Design decisions:**

- `LedgerEntry` keeps an 18-argument constructor that delegates with `threadKey = null`; only the stores, the in-memory fake, the contract and the reply sender use the 19-argument one.
- The thread cap refuses when **either** the thread count or the conversation count reaches it: the thread root comes from `References`, which a sender controls, so the thread key may only ever make the cap stricter.
- A redirect is recorded only for explicit addressing (target address, plus-tag, mention); a subject word or the default never counts as asking. In trigger mode with `correlateThreads` the correlation key still includes the routed agent, so a mail routed elsewhere starts that agent's conversation rather than being a redirect.
- A continued conversation whose memory cannot be read (other than "not found") defers the mail rather than skipping the owner's `allowedSenders`.
- An unknown stored `actWhen` (only possible around the save-time validation) reads as `addressed`, the quieter mode.
- Target `addresses` must be unique across targets, and an alias may not be another integration's address or alias.
- Phase 2 (the mail log) is not on this base: "the mail log shows it" is the ledger row's state and `lastError`.

```decision-log
| 2026-11-19 | Email addressing (`actWhen: addressed`) is a noise filter, not a security boundary; who may make an agent act stays with authentication, the sender lists and per-target `allowedSenders` | Email v2 plan §7: `In-Reply-To` is unsigned at Gmail | A default-on "must be addressed" check (aliases, lists and BCC deliver unaddressed mail) |
| 2026-11-19 | `maxRepliesPerThreadPerHour` counts the mail thread and the conversation, refusing at whichever is reached first | Email v2 plan F2: N senders in one thread got N times the cap | Counting the thread key alone (its root comes from sender-controlled `References`) |
```

## 📝 docs(email): who may continue a conversation, stated once and correctly (2026-12-02)

Repo: EDDI, branch `feat/email-addressing`. Docs only.

`docs/email-integration.md` ("A signature covers only some headers") said a continuation only reaches a conversation of
the same authenticated sender. With `threadParticipants: anyAuthenticatedParticipant` an authenticated address a reply
was sent to may continue it too (the `honorReplyTo` case the threads section already describes); the sentence now
names both and links there (CodeRabbit).

## 🐛 fix(email): thread index built concurrently, alias plus-address clash, `actWhen` display, operator continuation rule (2026-12-05)

Repo `labsai/EDDI`, branch `feat/email-addressing` (review follow-up, CodeRabbit).

- **`PostgresEmailMessageLedger`**: `idx_email_ledger_thread` is no longer a plain `CREATE INDEX` in the schema setup, which on a large existing ledger took a `SHARE` lock and blocked every node's ledger writes for the build. It is a late index now, built `CREATE INDEX CONCURRENTLY` on a background virtual thread after the schema is set up, as `PostgresAuditStore` does: a session advisory lock per index so replicas do not build it twice, an INVALID leftover of an interrupted build dropped and rebuilt, a build that ends INVALID retried (30 s, 2 min, 10 min), then a warning. `countByThreadSince` answers without the index until it exists. `PostgresEmailMessageLedgerUpgradeIT` holds the build back, checks the ledger works and the schema setup did not build the index, then builds it and checks `indisvalid`. Replaces the follow-up noted above. [`upgrading-from-6.5.md`](../upgrading-from-6.5.md#email-maxrepliesperthreadperhour-counts-the-mail-thread) says so.
- **`EmailChannelSupport`**: the deployment-wide address check also refuses an alias that is a plus-address of another integration's `address`, and an `address` whose plus-address another integration lists as an alias. Addressing counts a plus-address of the mailbox as addressing it, so both integrations would otherwise have treated the same mail as theirs. Test: `EmailChannelSupportTest.aliasPlusAddressClash`.
- **Manager**: the `actWhen` selector shows a stored value the way the backend reads it (trimmed, case ignored), so `" Addressed "` no longer displays as "Every mail".
- **Platform Operator prompt**: a continuation's sender passes when any target of the conversation's agent admits it; the routed target's `allowedSenders` decide only when no target names that agent any more (the prompt said both targets applied, which `EmailInboundProcessor.ownerAdmits` does not do). The branch's revision stays 87 (main is at 86); fingerprint refreshed.

