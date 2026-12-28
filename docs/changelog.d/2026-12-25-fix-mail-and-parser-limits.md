## 🛡️ fix(email, ingestion): tighter mail intake and parser limits (2026-12-25)

**Repo:** EDDI (`fix/mail-and-parser-limits`)

### What changed and why

**E-mail channel**

- **Hidden text is looked for in bounded time.** A mail whose style blocks are too elaborate to tell hidden from
  visible text with a set amount of work is refused as `parse_error:TOO_COMPLEX`, with a plain explanation in the mail log.
  The work is counted, not timed, and all HTML parts of a mail share it. Cascade layers and long
  values count for each element they are read for. While a mail waits for DNS only its header is read again.
- **Waiting mail no longer hides the mail behind it.** A poll lists on past mail that waits for a limit (at most ten
  listings), and the daily limits count turns by when they started, not by when the mail arrived.
- **A Message-ID belongs to the mail that is proven to carry it.** Mail without an aligned signature over its
  Message-ID gets a ledger row of its own, so it can no longer stand in for the genuine mail with that id. Held mail,
  resubmission and the grace period for DNS failures work on that row. Once 20
  mails are recorded under one Message-ID, further ones that fail the proof are only counted; the genuine one always gets
  its row. The order of arrival makes no difference, a mail
  handed back after a crash runs only as the same mail, and whether a thread is known no longer depends on how many
  refused mails name its Message-ID.
- **Delivery reports are believed only from whoever can know**: an authenticated mail system of the recipient, the
  mailbox, its SMTP provider or one of the new `trustedBounceDomains`. Any other report suppresses nobody; it shows in
  the mail log and the owner digest. The reply keeps one decision per recipient, whether it counts as sent or failed, and
  **Stop mail to this address** beside a recipient (or `POST …/email-suppressions` with `logRowId` and `address`) acts on
  exactly that one. If it was decided meanwhile, nothing is stopped and the log refreshes.
  A send-out to an address stopped by hand is refused with that reason and where to lift it.
  A requester whose address is stopped, or bounced, gets no copy of a send-out; the mail still goes out and the result says so.
- **Mail written to somebody else gets no extra rights.** When the signed `To`/`Cc` does not name the integration, the
  sender role's additional rights are withheld and the mail log says so. New: `acceptedRecipients` names lists and forwarding
  addresses, and `requireSignedRecipient` (off by default) refuses such mail. A reply to EDDI's mail counts as
  addressed only from somebody that mail was sent to.
- **An overall daily limit.** `maxTurnsPerDay` counts all senders together: 1000 by default for a conversation-mode
  mailbox with an empty `senderAllowlist`, otherwise none. Mail beyond it waits; the owners are told. Delivery reports and
  the self-test are processed all the same.
- The mail log explains these reasons in plain words, in all languages of the Manager.
- **A reply is submitted once.** The claim on it is checked and renewed right before each submission. A reply the
  mail server may have, but whose outcome could not be recorded, is not sent again: it ends `FAILED` with
  `OUTCOME_UNKNOWN`, and the owners get the notice `reply_unconfirmed`.
- **A send-out whose recipient's stop cannot be read is not given up for good**: the list is read again, and a repeated call tries
  the mail again, three attempts at most.
- **Records under a quoted spelling of an address count as that sender's**: a waiting reply is sent and a conversation is answered.
- **A send-out reads the recipient's stop again right before it is submitted.** An address stopped meanwhile gets no
  mail, and neither does anybody while that list cannot be read; the row says why. The requester's stop is read again too,
  right before the copy goes out; the mail itself does not depend on it, at the check before the approval either.
- **A reply's row agrees with its recipients.** It says that a recipient waits for a decision only while one does, also when
  a report and a decision come in at the same time, and it names a copy as bounced only when that is proven.
- **The audit ledger records a refusal only when the mail was refused**, not when it was put on hold or settled meanwhile.
- **Whose delivery report counts is told apart below shared provider domains.** Under `onmicrosoft.com`, `mailgun.org`,
  `sendgrid.net` and the like the whole name must be the same. Elsewhere a report counts from the recipient's domain and the names
  above and below it, not from one beside it, and the signature has to be from such a name too. The same holds for the SMTP provider:
  its domain and the names between it and the SMTP host count. Of a mailbox service only the exact domain does; and Exchange's own address is not believed from a public mailbox
  service. A delay is noted only when it is proven, like a failure.
- **One mail that cannot be processed does not hold up the others.** An unexpected error concerns that mail only: it is
  tried again with growing pauses, and after five tries the owners are told, once a day. It is refused as
  `failed:<exception>` then if other mail got through meanwhile, else after three days. An outage counts against no mail: the poll
  backs off as before. When it keeps the turn of a mail from starting, the mail is tried again with the same growing pauses, up to
  an hour, is never refused, and the owners are told.
- **An address in quotes is the same address**: `"alice"@example.com` is stopped, allowed and counted as
  `alice@example.com`, and a stop, list entry or waiting mail stored in quotes keeps working. A stop stored
  for a spelling with an unnecessary backslash (`"a\lice"@example.com`) has to be set again; it is
  cleared, exported and erased when the request uses that spelling, as are mail rows and email identities stored under one. An address with a plus-tag stays one of its own.
  In an export, a reply names the role of its recipient, and a bounced one is left out, under any spelling.
- **The approver of a held mail sees the address first**, then whether it was authenticated, then the name the sender gave, in
  quotes and on one line.
- **A mail is found again among copies with the same Message-ID**: first at the place it was last seen, then by size, up to 200
  copies, and among at most 1,000 mails that name that id. Where a limit ends the search, it says so instead of "not found",
  and a mail to be run again is looked for later, after 2 minutes to an hour, so that others get their turn.

**Document ingestion**

- **Sitemaps** are limited in URLs, tags and attributes, and a sitemap that was not read to its end is reported as
  incomplete, so no page is removed because of it. Text in CDATA sections, comments and quoted values does not count
  towards those limits. Plain-text sitemaps are read with any kind of line end, and UTF-16 and
  UTF-32 with a byte-order mark in every form.
- **JPEGs** are counted with the memory their decoding needs. A progressive JPEG that is too large is refused with the
  way out: save it as a baseline JPEG or make it smaller.
- **Hidden text**: Word text hidden through a style, one-point text in PowerPoint, and more ways to hide HTML
  (named and `hsl()` colours, zero scales, `margin` and `padding` shorthands) are left out. Ordinary visible text is
  kept, also where only the browser can tell (a CSS variable, a positioned or transformed element, right-aligned text). Also
  left out now: a `clip-path` that leaves nothing, `filter:opacity(0)`, `content-visibility:hidden`, elements moved far above
  the page, and text whose `-webkit-text-fill-color` is transparent or the background's colour. Text a gradient shows
  through is kept, and so is text whose `transform` a browser would ignore or whose `float` is `none`, as a browser has it. Long
  chains of Word styles are resolved in linear time. A rule in a style block that hides only elements of a certain
  `display` is held against the element it matches, and a `clip-path`, `filter` or gradient a browser would ignore is ignored.
- **Office files are read by their index.** The main document, its styles, the slides and the sheets are the ones the
  file's relationships name, whatever the parts are called; parts nothing refers to are left out. Without that index the usual
  names still count. Of alternative content one version is read, so a text box no longer appears twice. Document
  defaults and table styles count when Word text is hidden, and only a run's own properties say so. What a table's style hides
  ends at a text box in the table.
- **Style rules in mail are matched as a browser matches them**: by position, `:not()`, `:is()`, `:link` and attributes, with
  escapes. An attribute's value counts as it is written, unless the selector says `i` or HTML compares that attribute without case. A rule applies only to what it names; one that cannot be judged hides nothing. A tiny font size and a transparent
  colour count when a rule sets them, and the element's own style or a stronger rule wins. What stands beside an off-screen
  indent keeps the text only when it moves it. Lengths without a unit
  are ignored, long values are read. Behind transparent text a gradient counts in mail, a remote picture does not.
- **Visible text in newsletters is kept**: text over a background picture or gradient whatever its colour, an element a stronger
  rule shows again, one that only a class of another spelling would hide, and text hidden only where an `@supports` condition is
  known not to hold. The terms mail uses are known, with the answer of WebKit and Blink on a desktop; those for Firefox, old Edge or iOS alone do
  not hold, and `not` before them does. With any other condition, what the block hides is left out, unless a stronger rule that
  applies shows it, and what the block shows does not count; each part of a background it sets counts for itself. `*|` and `|` before a name in a selector are read.
- **What shows hidden text again has to do so for certain**: a rule in another cascade layer never does, and in mail no animation or
  transition does, as many mail programs run none. In an uploaded HTML file read for its visible text an animation counts by its last
  frame, under its exact name, when that frame stays or the animation runs for ten seconds or without end, unless the hiding
  declaration is important or the animation follows scrolling; a time or count only the browser can compute keeps the text. A background picture that cannot be
  seen (an empty address, a dot, one moved off the box) leaves the colour behind the text as it is.
- **A background picture shows text only when it surely lies behind all of it**: size, repetition and place are checked on each axis, and
  every colour of a gradient has to differ from the background and the text. An image set to `contain` that does not repeat
  leaves part of the box free, so the colour behind it counts.
- **`min-width` and `min-height` count** where a box is set to no size or a few pixels: text is kept where one of more than 10px,
  in an absolute unit, makes room for it and no rule takes that back. `block-size` and `inline-size` of zero are read as well.
- **A box without a size hides its text with any `overflow` that cuts it off**, such as `auto`, `scroll` or `clip`, or with `contain` or a
  `clip-path`, also where the element is a box only by its parent or a style rule; size containment without a height counts as no size.
  A mask of nothing but transparent gradients hides its element.
- **Colours set by style rules count in mail**, for the text and behind it: a dark text in a white card inside a dark wrapper is
  kept. Where a block that may not apply sets colours, the text is hidden when it can be close to one it may stand on.
- **Colours in mail are worked out in more notations**: `lab()`, `lch()`, `oklab()`, `oklch()`, `hwb()`, `color()`, the colours of the
  system, `light-dark()` and `var()`. One that only the browser can compute, such as `color-mix()`, hides the text. A translucent text
  colour is mixed with its background, `currentcolor` is read as a background, and the `text`, `link` and `vlink` colours of `<body>`
  count, so light text on a dark `bgcolor` is kept, as is a link without a colour of its own. A function or bracket still open at the end of a style is closed there.
  Variables are also put into colour functions, as in `rgb(15 23 42 / var(--opacity))`, and a backslash or a capital letter elsewhere in the
  style no longer keeps them from being read. Colour attributes are read by HTML's rules for legacy colours, and `color-scheme` without case.
  A gradient whose direction or colour stops a browser refuses leaves the background declared before it, and
  gradients in a `style` attribute count by their colour stops; other lists in it, such as fonts and shadows, do not.
- **Long attributes, names and class lists in style rules are compared in one pass** and paid for by their length, for every
  element they are asked for.
- **Reading backgrounds is part of the counted work**, in mail, pages and files. One with more than 64 layers is not read: it hides the
  text in mail and leaves it on a page.
- **Markdown written from HTML** stays within about twice the length asked for before it is cut, markup included.
- **Limits hold for more files.** A sitemap's charset is decided once, before its tags are counted, and one that is not compatible with ASCII is
  refused with a reason (UTF-16 and UTF-32 with a byte-order mark are read). A PDF whose page tree is nested too deeply, and an Office file with more than 20,000 relationships, are
  refused with a reason as well, and PNG text chunks are no longer inflated.
- **Office attributes and styles are read by namespace and kind**: an attribute of another namespace changes nothing, a style
  that is missing or of the wrong kind falls back to the default one, one without a type is a paragraph style, and a workbook without relationships is read in its own order.
- **Fallback content** of `video`, `audio` and `object` is no longer read from web pages and uploaded HTML; it stays in
  mail.
- **Page renders**: a render its caller gave up on leaves the waiting queue at once, so the next one is no longer
  refused as busy while nothing is waiting.

### After upgrading

- Nothing has to be configured. On PostgreSQL four columns are added and two indexes are built in the background.
- Finish the upgrade on all nodes, and do not go back while mail is held: an earlier version cannot find such mail in the
  mailbox again ([upgrade notes](../email-integration.md#operations)).
- A conversation mailbox open to any sender that starts more than 1000 turns a day needs `maxTurnsPerDay` set. After
  a start the log names, once, every polled integration that runs on the default.
- If a role such as `owner` is withheld for mail that arrives through a list or BCC, add the list's address to
  `acceptedRecipients`.
- If your mail relay writes delivery reports under a domain of its own, or from servers beside your SMTP host, add that domain
  to `trustedBounceDomains`; for Amazon SES that is `amazonses.com`, for Exchange
  Online that is your tenant's name, such as `contoso.onmicrosoft.com`.
- Uploaded Office files are read anew only when they are ingested again. A slide or sheet that the file no longer lists
  then disappears from the knowledge base.
- A reply interrupted while it was being submitted used to be sent again and could arrive twice. It now ends as
  `OUTCOME_UNKNOWN`; look for the notice `reply_unconfirmed` and answer by hand if the sender did not get it.

The Manager loads the Platform Operator's prompt on demand, which keeps every page's first load within its budget.

### Design decisions

- `requireSignedRecipient` is opt-in: BCC, aliases and lists are ordinary ways for mail to arrive.
- Where only a browser could tell whether text shows, the text is kept.
- Unproven delivery reports are kept visible instead of dropped, since many genuine reports are not signed.

**Files:** [`EmailInboundProcessor.java`](../../src/main/java/ai/labs/eddi/integrations/email/EmailInboundProcessor.java),
[`DeliveryReportProof.java`](../../src/main/java/ai/labs/eddi/integrations/email/reply/DeliveryReportProof.java),
[`HiddenStylesheetRules.java`](../../src/main/java/ai/labs/eddi/modules/ingestion/HiddenStylesheetRules.java),
[`WebCrawler.java`](../../src/main/java/ai/labs/eddi/modules/ingestion/crawl/WebCrawler.java),
[`CssSelector.java`](../../src/main/java/ai/labs/eddi/modules/ingestion/CssSelector.java),
[`XmlStructure.java`](../../src/main/java/ai/labs/eddi/modules/ingestion/crawl/XmlStructure.java),
[`JpegCoefficients.java`](../../src/main/java/ai/labs/eddi/modules/ingestion/extract/JpegCoefficients.java),
docs: [email integration](../email-integration.md), [RAG](../rag.md)
