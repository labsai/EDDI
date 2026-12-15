## fix(rag,attachments,llm): knowledge-base updates keep their sources, and fifteen more review findings (2026-12-01)

**Repo:** EDDI · **Branch:** `fix/ingestion-rag-llm`

From the 2026-11-30 code and security review: knowledge bases and ingestion, attachments
and the model task. One High and fifteen Medium findings; each fix has a test that fails without it.

### Knowledge bases and ingestion

- **An update without source ids no longer deletes what the sources ingested (High).** Every
  source of an update body without an `id` got a fresh one before the stored version was read, so
  the stored source counted as removed: a `200` save deleted its vectors, run history and schedule
  and, for an upload source, its files, which exist nowhere else. The documented body carries no
  source id, and an archive from another instance carries that instance's. New
  `IngestionSourceIdentity` (`configs/rag/rest`): a source the stored version does not know by id
  takes over the id of the stored source with the same name and type that nothing else in the body
  claims (sources that share a name in order). The id taken over is the stored source's effective
  id, so a source stored without one (an old ZIP import, keyed by its name) keeps its state too.
  `RestRagStore.updateRag` calls it once, between reading the previous version and computing which
  sources were removed; import, sync and upgrade go through the same method.
- **Moving a knowledge base to another server clears its ingestion state.**
  `KnowledgeBaseStorage.locationKey` now includes the server parameters (host, port, database,
  connection string, server URL, tenant), resolved with the factory's defaults and with a URL's
  user and password left out and a port read as a number, as the vector-space location reads it.
  In the per-id layout the table name does not change with the server, so a move to another
  database kept the state and every run reported each document unchanged against an empty store.
  Both users of the key, the save and the after-run clean-up, follow.
- **A stored hub page that cannot be read makes the crawl incomplete.** A page that fails without
  saying anything about its content (transport error, 5xx, 408, 429, 401, 403, empty body) adds no
  links, so the pages only reachable through it were reported missing and removed after two runs.
  `WebCrawler` now marks discovery incomplete when such a page was stored by an earlier run and its
  links would be followed (new `CrawlSink.isKnown`, answered from the source's state by
  `WebSourceConnector`). A link that was never stored, such as a login page that always refuses,
  does not block reconciliation.
  A hub that redirects is looked up, and its failure reported, under the URL it ended up at, where it
  is stored. Not covered: a hub stored only under an id the failing fetch does not reach (a redirect
  that no longer happens, a page that defers to its canonical) - that needs a stored record of
  requested URLs per source.
- **The hidden-content filter reads more of the CSS syntax that decides which declaration hides.**
  It is not a CSS parser and does not read CSS as a browser does: it reads comments, strings,
  escapes, blocks, the `!important` flag and the value grammar of the properties its checks look at
  (display, visibility, opacity, font-size, the sizes and offsets, colours, the background
  shorthand's colour, overflow, position, clip, transform, mso-hide). It expands no shorthand
  beyond `background` over `background-color`, computes no `calc()` or `var()`, does not judge a
  function's arguments beyond colour, clip and transform functions, converts only hex, `rgb()` and
  21 named colours to RGB (any other valid colour is "unknown" as a text colour and never compared;
  as a background it is not read at all, so the inherited background stays - white in mail, where
  white text on `background:royalblue` is still dropped), takes viewport
  units as 10px and `ex`/`ch` as half an em, and knows nothing of properties it does not check.
  `HiddenContentFilter.declarations`
  removes comments before splitting and decodes CSS escapes, so `display:/**/none`, a comment
  after the `!` of `!important`, and `display:n\6fne` no longer let hidden text through to the
  model. A decoded character stays part of its identifier: `display:none;display:block\ `,
  `block \!important`, `font-size:\31 6px`, `color:\23 f00` and `opacity:1\65 2` are declarations a
  browser drops, so the earlier hiding one stands (`unescaped` turns every decoded character that is
  not a letter, a digit inside a `#` colour or a hyphen in a property name into U+FFFD; code point
  0, surrogates and a trailing backslash too). Whitespace and case are ASCII, as in CSS (an em space
  after `block` or a Kelvin sign for `k` is not the keyword), whitespace runs are collapsed before
  the 200-character cap, numbers take a sign, an exponent and any number of digits but no space
  before the unit, blocks close only on their own closer (`x:(];display:block;y:)` is one
  declaration), `display` takes one keyword or a combination CSS defines (`block block` is
  dropped), a function counts only by a name the property takes (`font-size:x()` is dropped,
  `calc()` and `var()` are "cannot tell"), a negative size is dropped, a colour function is valid
  only with arguments a browser takes (`rgb(0deg 0 0)`, `rgb(0%, 0, 0)`, `hsl(0, 0, 0)` and
  `color(x 1 0 0)` are dropped; zero alpha in any of them is transparent), a number too large for a
  double is bounded instead of turning a zero parent size into not-a-number, a zero `clip` or
  `scale()` hides however zero is written, and `!important` on `background` is honoured when the
  value is one layer of known tokens with one colour (`background:#000 zzz!important` claims
  nothing). A `background` with a colour also replaces an earlier `background-color` and shares its
  priority with it, the one shorthand relation the filter follows. In the other direction,
  text that sets a colour or a font size of its own inside a transparent or zero-size block is kept
  (`color:darkred`, `hsl()`, a system colour; `font-size:medium`, `2vw`): a valid colour the filter
  cannot convert to RGB is unknown rather than the parent's. A value only the browser computes
  (`var()`, `calc()`, `clamp()`) ends an inherited hidden state on pages and uploads but not in
  mail, where hiding more costs little. (#1489 already made `!important` case- and space-insensitive, let an important declaration
  win over a later normal one, and dropped invalid `display` and `visibility` values; merged with
  it, an invalid value still neither sets the property nor claims its priority.) A later
  declaration a browser drops (`opacity:0;opacity:bogus`, `color:transparent;color:x`) no longer
  replaces an earlier hiding one for any property the hiding checks read: `HiddenContentFilter.validValue`
  now also judges opacity, font-size, sizes and offsets, colours (every CSS colour keyword is
  known, so a valid named colour is not dropped), overflow, position, clip, transform and
  mso-hide; a `var()` or `calc()` value, which only the browser computes, is "cannot tell" and
  claims no priority. A brace, quote or comment opener inside a CSS string
  (`.x{content:"{"} .a{display:none}`) no longer swallows the style rules after it
  (`HiddenStylesheetRules.skipBlock`, `readRule`).
  Declarations are split by a scan that honours strings, escapes, parentheses, brackets and braces
  (`display:none;content:';display:block'` is not display:block), at-rule preludes skip strings
  (`@import "{"`), and rule bodies skip parenthesised parts (`url({)`).
- **List indentation is bounded and charged.** `HtmlToMarkdownConverter.appendList` wrote four
  spaces per nesting level in front of every item, up to about 198 levels, and charged them to no
  budget: an empty `<li>` cost about 800 output characters, so a few megabytes of nested lists in a
  mail (converted with no character cap), a crawled page or a scraped one built several hundred
  megabytes. The indent is now capped at the eight levels other prefixes use, an item that renders
  nothing is dropped (its number is kept), and the indent and marker of an item that stays count
  against the walk budget. Also: a `<dl>` whose terms are grouped in `<div>` keeps its
  terms and definitions; they were dropped.

### Attachments

- **An upload without a declared type, or declared `application/octet-stream`, is accepted** and
  stored under the type its signature gives. It was compared with the detected type like a specific
  claim, so a PNG from Go's `CreateFormFile`, curl or a typeless browser file was refused as a "MIME
  type mismatch". `MimeValidator.isUndeclared` / `declaredOrNull`; the upload endpoint passes
  `null` to the store for such a part. A specific type that contradicts the content is still
  refused. `AttachmentStoreContract` covers both stores.

### The model task and its tools

- **`rememberFact` with `group` visibility outside a group stores the entry as `self`,** the rule
  a `longTerm` property follows. A group entry without group ids matched no reader. Narrowed after
  the permission check, so an agent that only allows `group` is not refused one-to-one.
- **A rejection after an already executed call reports the execution.** When a resume ran an
  approved call and was lost before it was stored, the restored pause could be rejected (by a
  reviewer, or the re-armed `AUTO_REJECT` timeout) and the model was told `REJECTED_BY_REVIEWER`
  for a side effect that had happened. `ToolLoopResumer` now reads the journal on the reject branch
  (never claims): `ALREADY_EXECUTED` with the stored result, or `EXECUTION_OUTCOME_UNKNOWN`.
- **The `onError` fallback of a task with tools reaches the conversation output.** The tool loop
  reports agent mode only once it returns, so its failure looked like a plain chat task and the
  fallback was streamed but never stored. `LlmTask` now decides as the spend-refusal path does;
  a failure while assembling the tools counts as "has tools" and cannot escape the handler.
- **The web scraper limits `:has()`.** jsoup re-walks the whole subtree for each candidate, and
  nested levels multiply (measured on jsoup 1.24.1: four levels on 200 nested elements, 49 s; on
  500, over an hour), on a parser worker no timeout can stop. Inside `:has()` a nested `:has()`,
  `:contains()`, `:containsWholeText()` and positional pseudos are refused before the fetch, and one
  plain `:has()` is refused on a page with more than 50 million element/descendant pairs.
  `:has()` left of a combinator is refused too: it is evaluated again for every candidate below it
  (`*:has(zzz) > p`: 13 s on 20,000 paragraphs).
  This also holds when the `:has()` sits inside `:not()` or `:is()` and the wrapper is left of the
  combinator (`*:not(:has(zzz)) > p`).
- **The tenant cost reservation prices catalog models.** `ModelCallBound` looked the catalog up by
  a bare model name (single model) or none (cascade step, resumed cascade step), so a model priced
  only by the catalog reserved $0. It now uses `<type>/<model>`, as metering does, and a cascade
  step is priced and capped with the task's parameters under its own, so a task-level `maxTokens`
  is no longer replaced by the default cap. A step that inherits the task's model is priced at the
  name the task resolved (a `${vars:...}` reference included), and a resumed cascade step at the
  parameters the resume runs with. A step's own `${vars:...}` model or type is still not resolved by
  the bound and reserves $0. Operators with `eddi.tenant.quota.cost-reservation.enabled` will see
  larger holds for these models.

- **The `prompt` parameter replaces this turn's input, and only that.** It removed the last
  message of the history whatever it was: in a turn that already had output (an earlier LLM task, an
  output step) it deleted that answer and left the input in place, and in a turn without input it
  deleted the previous turn's answer. `ConversationHistoryBuilder.replaceCurrentInput` now appends
  the prompt instead when the history does not end on the current input.
- **Rolling summary: the step window no longer cuts the verbatim window, and says when it cuts.**
  A step limit (`conversationHistoryLimit`, default 10) at or below `recentWindowSteps` is raised to
  `recentWindowSteps + 1` while a summary is active (`ConversationHistoryBuilder.stepLimitWithSummary`),
  and when the limit still drops turns the summary has not reached (a stalled summarizer), the
  history starts with an omission marker instead of a silent gap. Those turns are still neither
  sent nor recallable; whether to send them or let the recall tool reach them is open.
- **A `toolCallGuardrails` pointer reaches into an argument sent JSON-encoded.** The schema check
  accepts an object or array argument as a JSON string and the executor sends it decoded, but a
  pointer such as `/requestBody/comment` stopped at the string and screened nothing, without
  failMode or audit record. `ArgumentFields` now follows the pointer into the decoded object, and a
  rewrite is encoded back into the string. All pointers into one encoded argument share one decode,
  so a second rewrite does not undo the first; a rewrite whose text is no longer what is sent (the
  string or the whole document rewritten through another pointer) is refused, which refuses the
  call. Arguments nothing rewrote are still sent byte for byte.

- **A team's own prompt snippet stays injected when it is made `internal`.** A team-space agent
  is a caller without a personal identity, and `internal` is granted to signed-in callers only, so
  `PromptSnippetService` dropped the team's own snippet from every prompt once its visibility was
  widened from `space` to `internal`, with no error. A snippet filed in the agent's own space is now
  used whatever its visibility, except a teammate's `private` one.

Docs: `rag.md`, `attachments-guide.md`, `user-memory.md`, `hitl.md`, `langchain.md`, `prompt-snippets-guide.md`,
`tool-call-guardrails.md`.

**Review follow-ups (2026-12-13).** A pgvector `database` name keeps its whitespace in the knowledge base's location key (the factory passes it unchanged); MongoDB `proxyUsername` and `proxyPassword` options are left out of it like the user info, so rotating them does not clear ingestion state. The hidden-content filter reads an unquoted `url(...)` as one token (its `/*` is no comment), ends a CSS string at a form feed or carriage return, skips comments inside function arguments in a stylesheet, and no longer reads `scale(0px)` as a zero scale. The web scraper refuses `:containsData()` inside `:has()` and no longer reads a skipped literal span as a descendant combinator (`div:has(a)[data-x].card`). A rolling-summary `recentWindowSteps` below 1 gets the summarizer's default in the history limit.

```decision-log
| 2026-12-01 | An ingestion source without an id in an update body is the stored source of the same name and type, and keeps its id | The documented body carries no id, and treating it as new deleted the stored source's vectors and uploaded files on a 200 | Refusing id-less updates (breaks every documented client); requiring ids from archives (does not help the REST case) |
| 2026-12-01 | A crawl reports incomplete discovery only for an unreadable page an earlier run stored, not for any unreadable non-leaf page | A link that has never answered (a login page that always refuses) would otherwise keep a source from ever reconciling deletions | Marking every unreadable non-leaf page; counting unreachable errors in coveredWholeSource |
| 2026-12-01 | Rolling summary: the step limit is raised to recentWindowSteps + 1 and a cut is announced, but turns a stalled summarizer leaves behind stay outside the window | Sending them all makes the request unbounded while the summarizer is down; making the recall tool reach them is a larger change left for a decision | Ignoring the step limit past the boundary; extending the recall tool now |
```

## Review follow-ups: hidden-content CSS tokens and :has() work estimate (2026-12-13)

Branch `fix/ingestion-rag-llm`. `HiddenContentFilter` no longer reads `#url(` or `@url(` as the `url(` function, so a hash token cannot open a comment that hides `display:none` from the filter. `validTransform` rejects `scale*()` arguments that are not numbers or percentages, so an invalid later `scale(0px)` no longer replaces an earlier valid `scale(0)`. `WebScraperTool.hasScanWork` now charges every node, comments and text included, to its ancestors, because `:has()` walks them all.

## Review follow-ups: URL brackets, repeat keywords, rem root, deletion guard, cap key (2026-12-13)

Branch `fix/ingestion-rag-llm`. `HiddenContentFilter.splitDeclarations` skips an unquoted `url(...)` as one token, so a `[` inside it no longer swallows the next `;` and the declaration after it. `rem` resolves against the document root's own font size (the root's own `rem` against the initial 16px). A `background` with more than two repeat keywords is invalid and replaces nothing, `background:none` resets `background-color`, and `scale()` takes one or two arguments (`scale(0, 0, 0)` is dropped as a browser does). `WebScraperTool` rejects `:first-child` and `:last-child` inside `:has()` (they walk siblings) and budgets the own-text predicates under `:has()` by text length times depth times the number of predicates (`MAX_HAS_TEXT_WORK`). `WebSourceConnector` asks `DiscoveryContext.storedByEarlierRun`, which a rebuild does not clear, so an unreadable stored hub still blocks deletion reconciliation. `ModelCallBound` reads the output cap key of the step's provider (`maxOutputTokens` for Gemini, `maxTokens` otherwise) and resolves a step's own `${vars:...}` model name before pricing it. `KnowledgeBaseStorage` also drops `proxyUsername` and `proxyPassword` after a `;` option separator.
