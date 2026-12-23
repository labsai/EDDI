## 🔒 fix(email): the mail parser's work stays proportional to the mail (2026-12-22)

**Repo:** EDDI (`fix/mail-text-parsing`)

Every step of the mail parser now reads its input in one pass or has a limit, and every unexpected failure is a refusal
the caller records. The limits hold in the parser itself, so every caller has them.

### What changed and why

**1 — Runs of line breaks and folded headers.**

- `HtmlToMarkdownConverter` collapses line breaks with a possessive group, which Java's regex engine reads in a loop;
  the result is the same. This also covers web pages and uploaded HTML files, which use the same converter.
- Headers are unfolded by `HeaderFolding`, in one pass and with the result of the mail library's `MimeUtility.unfold`; a
  test compares the two on every value of up to seven significant characters and on generated long ones. Address headers
  are handed to the library on one line, because its address parser unfolds once more.
- The header block of each MIME part has the limit the mail's own header block has (`MailLimits.maxHeaderBytes`, 256
  KB). It is checked before the mail library builds an object for every line of it. A part over it refuses the mail as
  `too_large`, and so do the blocks of all parts together over 1 MB (`MailLimits.maxPartHeaderBytes`), which is four
  kilobytes for each of the 256 parts a mail may have. Of a message enclosed in a delivery report, which is read for its
  `Message-ID` only, as many bytes are read.
- An unexpected failure anywhere in the parse leaves as `MailParseException(MALFORMED)`, so the mail is recorded as
  refused (`parse_error:MALFORMED`). Before, only runtime exceptions in the walk over the MIME parts did. Running out of
  memory is still passed on. The cause is logged once, as a warning with its stack trace (at most 60 frames) and without
  the exceptions' messages, which can quote the mail (`RedactedThrowable.withoutMessages`).

**2 — Quoted Outlook headers and address lists.**

- `QuoteStripper` looks for Outlook's header block in HTML (From, Sent, To, Subject in one paragraph) with one scan over
  the labels, where it used one regular expression for the whole block. The old expression is kept in the test as the
  reference; both decide the same on 100,000 generated texts and on hand-written ones in English, German and French. The
  search's budget for one document also counts the nodes it walks, not only their text.
- `AddressNormalizer` hands the mail library's address parser at most 4,096 characters at once. A longer list is read by
  `AddressListReader`, in one pass and by the library's own rules: whatever separates the recipients (commas,
  semicolons, or nothing but a blank between addresses in angle brackets), groups, nested comments and unbalanced
  brackets mean the same in a long list as in a short one. A test compares the two on every text of up to four
  significant characters and on generated lists.
- `invalid_address_skipped` is also reported where recipients end up in something that is not a mailbox: a group inside
  a group, an address in front of a group's name, or a display name that holds several addresses.
- Of one mail, 2,000 entries of `To`, 2,000 of `Cc` and 50 of `Reply-To` are read, and 400 encoded words decoded in
  each. Every header has its own limit, so none is left unread because another one is long. A mail with more is flagged
  with the new anomaly `address_list_truncated`, and `replyReview: external` treats it as naming an external recipient.
- A `From` longer than 4,096 characters is no sender (`blocked:no_single_sender`). It is not split: a sender is not
  picked out of the pieces.

**3 — Delivery reports, very long plain text, and the case of addresses.**

- `DeliveryStatusFields` collects the continuation lines of a field in one buffer.
- The plain text of one mail (all text parts together) is cut at a million characters, before `format=flowed` is
  decoded, the alternatives are compared and the quoted history is looked for. The new setting
  `eddi.email.max-plain-characters` changes the limit, as `eddi.email.max-html-characters` does for the HTML. A mail
  that is cut carries the new anomaly `text_truncated`, its mentions do not count, and the text counts as truncated even
  when the cut fell into quoted history. With a cut plain text, `alternatives_diverge` is still reported when the plain
  text says things the HTML does not; the other direction could be the cut itself.
- Addresses are lower-cased by one method, `AddressNormalizer.lowerCase`, wherever a whole address is compared or
  recorded: suppressions, the loop guard, the integration's own address with a plus-tag, refused recipients, and the
  pseudonyms in the audit ledger and the log. It covers the letters of every script (`JÜRGEN@…` and `jürgen@…` are one
  sender, as before), does not depend on the locale of the JVM, and never turns a letter outside ASCII into an ASCII
  one. The send-out grant names the requester exactly as the mail channel identified the sender.

**4 — HTML in one pass.**

- Comments, hidden and page-furniture elements and quoted history are taken out of an HTML document together:
  `HtmlNodes.removeAll` writes the children of each parent anew once. It serves `HiddenContentFilter` (every mode),
  `HiddenStylesheetRules`, `HtmlToMarkdownConverter` and `QuoteStripper`. This covers mail, web pages and uploaded HTML
  files. The resulting document is the same; a test compares it with the removal one by one on 2,000 generated documents
  and on pages of this repository.
- The search for a heading that repeats the page title reads headings within headings at most nine levels deep.
- The text in `progress`, `meter` and `datalist` elements is left out, since browsers show a control in its place. This
  holds for mail, web pages and uploaded HTML files.

**5 — Pages that are one form.**

- `HtmlToMarkdownConverter` dropped every `form`, so a page built with ASP.NET Web Forms, which puts the whole body into
  one, was read as its title only. `PageForms` now keeps a form that holds the page: one with the page's `main`,
  `article` or navigation in it, or with more text than the rest of the body and at least 150 characters (blanks and
  labels not counted) for each field to fill in. Its controls, buttons and page header go as before, and so do search
  boxes, logins, newsletter and contact forms with all their text. The id and the action of a form do not matter. This
  holds for web pages, uploaded HTML files, the web scraper tool and HTML mail.
- A page already in a knowledge base gets its text when the source downloads it again. A page its server reports as
  unchanged, and an uploaded file, keep the old text until they change or are ingested anew.

**6 — Small mistakes of senders' programs.**

The parser asked the mail library to be lenient, by settings on the mail session that the library reads as system
properties only, so they had no effect. The parser handles the cases itself now:

- A parameter value without the quotes it needs (`name=My File.pdf`) is quoted by `HeaderParameters` and the header is
  read again, for `Content-Type` and `Content-Disposition`. Before, the whole type was unreadable, and the part was
  taken for text. Of a quoted value that other text follows (`filename="a.pdf" b`), the quoted part is the value, as in
  mail programs.
- Base64 is decoded by `Base64PartStream`. Content with something odd in it is read whole, as the mail library reads it:
  encoded piece by piece, so that padding also stands in the middle, or with blanks, control characters or other stray
  characters in it. Where the padding is missing, the mail library refuses the whole part; now it is read, and that is
  no damage.
- Damaged base64 is read as far as it is intact, and the mail carries the new anomaly `damaged_base64`. The mail library
  refuses a part whose characters do not come out even, for instance because one is missing. Before, such a text was
  empty, and such an attachment was reported as `too_large`. Now the content is read up to the first thing in
  it that no encoder writes. Without such a place nothing shows where the damage is, and all of it is read. A damaged
  text also counts as cut (`text_truncated` or `html_truncated`), so its mentions do not count.
- Text behind the base64, such as the footer of a mailing list, is not read and is reported as `damaged_base64` too:
  behind padding, behind a line of signs (`____`, `-- `), and where it reads like sentences. Before, it was either
  decoded with the content or the reason for refusing the part. A few plain words directly behind the content that
  happen to come out even as base64 are still decoded with it.
- `textTruncated` is also set when the HTML of a mail without plain text was cut.
- The preview of a held mail reads the mail within the configured limits (`eddi.email.max-html-characters`,
  `eddi.email.max-plain-characters`), as the turn does.
- Under a transfer encoding that does not exist the content is taken as it is, and the mail carries the new anomaly
  `unknown_transfer_encoding`. Before, the text was empty.
- A multipart without any part is still reported as `malformed_part`; the setting that would have accepted it silently
  is gone with the others.

### Design decisions

- **An oversized part header refuses the mail; it is not cut.** The mail library reads `Content-Type`,
  `Content-Disposition` and `Content-Transfer-Encoding` itself, from the whole header. If EDDI cut its own copy, the two
  could read different boundaries or file names. A `Content-Type` over 16,000 characters is still refused, and
  identifier and signal headers are still read up to 16,000 characters, as before. Long `To` and `References` headers of
  ordinary mail are unaffected.
- **The lenient settings are not set as system properties.** They would change every user of the mail library in the
  JVM, and depend on being set before its classes load.
- **A malformed type never makes a multipart, and never makes a whole message an enclosed one.** For an unsigned
  `Content-Type` the signature check takes a type the library cannot read for text, and the parser must read the same.

### Review follow-up

- A `Reply-To` is not honoured for a mail flagged `address_list_truncated`, whichever of its lists was cut: the reply goes
  to the authenticated `From`. With more `Reply-To` entries than are read, one valid mailbox could look like the only one.
- `textTruncated` is also set when a damaged or cut plain text left nothing, and the preview of a held mail reports the
  parser's cut, not only its own.
- A form inside forms takes its text and fields out of every enclosing form when it goes, a field inside noise does not
  count, and a form with a `main` or `navigation` role holds the page itself.
- The reader for long address lists follows `mail.mime.address.ignorebogusgroupname`, as the mail library does.
- **Known limit, not changed.** `AddressNormalizer.lowerCase` no longer folds U+212A (Kelvin sign) and U+0130. 6.7
  folded both, so a suppression or ledger entry written by 6.7 for an address holding one of them is keyed by the old
  spelling and is not found under the new one. Every other address hashes as before. Looking up the old key too would
  reach the entry of the ASCII look-alike for the Kelvin sign, so no fallback was added.

**Files:** [`AddressListReader.java`](../../src/main/java/ai/labs/eddi/engine/mail/AddressListReader.java),
[`DeliveryStatusFields.java`](../../src/main/java/ai/labs/eddi/engine/mail/DeliveryStatusFields.java),
[`MailLimits.java`](../../src/main/java/ai/labs/eddi/engine/mail/MailLimits.java),
[`MentionExtractor.java`](../../src/main/java/ai/labs/eddi/engine/mail/MentionExtractor.java),
[`QuoteStripper.java`](../../src/main/java/ai/labs/eddi/engine/mail/QuoteStripper.java),
[`EmailReplyRecipients.java`](../../src/main/java/ai/labs/eddi/integrations/email/reply/EmailReplyRecipients.java),
[`HeaderFolding.java`](../../src/main/java/ai/labs/eddi/engine/mail/HeaderFolding.java),
[`HeaderParameters.java`](../../src/main/java/ai/labs/eddi/engine/mail/HeaderParameters.java),
[`MimeMessageParser.java`](../../src/main/java/ai/labs/eddi/engine/mail/MimeMessageParser.java),
[`AddressNormalizer.java`](../../src/main/java/ai/labs/eddi/engine/mail/AddressNormalizer.java),
[`IEmailSuppressionStore.java`](../../src/main/java/ai/labs/eddi/integrations/email/ledger/IEmailSuppressionStore.java),
[`EmailInboundProcessor.java`](../../src/main/java/ai/labs/eddi/integrations/email/EmailInboundProcessor.java),
[`EmailHeldMailReview.java`](../../src/main/java/ai/labs/eddi/integrations/email/EmailHeldMailReview.java),
[`SendOutGrant.java`](../../src/main/java/ai/labs/eddi/engine/security/SendOutGrant.java),
[`Base64PartStream.java`](../../src/main/java/ai/labs/eddi/engine/mail/Base64PartStream.java),
[`RedactedThrowable.java`](../../src/main/java/ai/labs/eddi/engine/runtime/RedactedThrowable.java),
[`HtmlNodes.java`](../../src/main/java/ai/labs/eddi/modules/ingestion/HtmlNodes.java),
[`PageForms.java`](../../src/main/java/ai/labs/eddi/modules/ingestion/PageForms.java),
[`HiddenContentFilter.java`](../../src/main/java/ai/labs/eddi/modules/ingestion/HiddenContentFilter.java),
[`HtmlToMarkdownConverter.java`](../../src/main/java/ai/labs/eddi/modules/ingestion/HtmlToMarkdownConverter.java)
