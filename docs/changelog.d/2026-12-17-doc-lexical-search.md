## feat(documents): lexical searchDocument (2026-12-17)

**Repo:** EDDI (`feat/doc-lexical-search`, target branch `main`; built on WP-4.4a (#1697) and WP-4.3b (#1685), both merged, and rebased onto `main` after #1697 was squash-merged). Work package WP-4.4b of the PDF documents plan.

### What changed and why

A large document is read by a background job and reaches a model as a card. Before this package, the only way into it was a unit or a page range the model had to guess. `searchDocument` finds the pages that mention given words, so that a model can then read those pages or hand them on. Large uploads (WP-4.5) are planned after this package for that reason (invariant I10).

- **`searchDocument(file, query, maxResults)`** (`DocumentTools`, assembled with `describeDocument` and `readDocumentUnit`, so it has the same gate: `structure` not `OFF` and a stored PDF in memory). It returns the best pages, best first, each with its pages as `p<from>-<to>` (the form `readDocumentUnit` reads and `converseWithAgent` hands on as `file#p<from>-<to>`), the unit label when this agent's structure is already stored, a snippet behind the fixed data header, and a score. The first line says the search is **lexical** and matches words, not meaning. `file#p641-1200` or `file#u3` limits the search to those pages.
- **`LexicalDocumentSearch`** (`engine/documents/search`): BM25 (k1 1.2, b 0.75), one passage per page, words being runs of letters and digits compared case-insensitively. It keeps per-page counts of the query words, page lengths and a snippet for matching pages, and computes the scores once every page has been read. Nothing is persisted. It returns a `DocumentSearchResult` carrying a `Mode` (`LEXICAL`; `SEMANTIC` is reserved for WP-6.2), the passages, the pages searched and why a search stopped early.
- **Where the text comes from.** For a document a job has read, the job's `TEXT_PART`s are opened one at a time as streams (`store.open`) and read a block at a time (`DocumentParts.textParts` / `readText`, new). The PDF is never opened. A page stored in two parts is read from the first part. A part whose envelope does not match its name is skipped, and its pages are not reported as searched. While the job is still reading, the pages read so far are searched and the answer gives the processing state; a finished job with unread windows (`PARTIAL`, whose unread windows are stored as text parts without text) is reported too. A small document no job has read is searched in the turn through `DocumentStructureService.blocks` (text only), within `ExtractionLimits.defaults()` and at most `max-scan-bytes` characters; when the read stops early (its closing note, now `PdfStructureExtractor.NOTE_TEXT_CUT` / `NOTE_PAGES_CUT`), the answer is a partial search over the pages read whole. A large document — above the memory guard, or over the task's `large` threshold — that no job has read is not searched in the turn: the job is requested, and the answer says so, as `describeDocument` does.
- **Caps.**
  - `eddi.documents.tools.max-searches-per-turn` (5) per LLM task and turn, counted on the step (`documents:searches:<taskId>`) before any text is read.
  - Queries of at most 500 characters, of which at most 32 distinct words are searched for.
  - `maxResults` from 1 to 20, 5 by default.
  - `eddi.documents.search.max-scan-bytes` (64 MiB) of stored text per search. A part whose stored size would take the total past the cap is not opened, and a stream that turns out longer than its stated size is cut at the cap. The answer then begins `Partial search:`, names the pages searched and gives the page range to search next.
- **Access.** The file is named through the conversation's listing (`lookup`), like the other document tools. A file of another conversation, or one an input guardrail withheld here, is "not found", and none of its data is read. Every store read passes the conversation's id.
- **Card.** The card's tools line names `searchDocument` too: an agent that has the document tools always has it.
- **Meter** `eddi.document.search{mode}` (`eddi_document_search_total`): `docs/metrics.md`, and a target on the attachments panel of the Full Metrics Reference dashboard. The Kubernetes split copy (part 2) was regenerated with a Node port of `split_dashboard`/`serialise` from `scripts/sync-monitoring-assets.py`, checked first to reproduce all three committed parts byte for byte. The cut points did not move.
- **Docs:** `docs/document-handover.md` (the tool, availability, limits, the card example, tool-name collisions), `docs/configuration-reference.md`, `application.properties`, `docs/metrics.md`.

### Design decisions

- **One passage per page.** A page is what a model can read or hand on next, and a page range is authoritative, whereas a unit is only a label. Adjacent matching pages are listed separately.
- **The page is decided per page, never by guessing a unit.** The unit label comes only from a structure that is already stored (`availableManifest`). A search never extracts one for a large document, and a unit of a large document is searched only once its structure is stored. A page range that is not one (`#p9-4`, `#p0-3`) is refused before it is counted.
- **The scan cap is checked against the stored size before a part is opened.** Coverage therefore stays contiguous and the reply names one range to continue from. Re-searching the same opening pages would never reach the rest.
- **No designer key.** Both limits are operator properties, as the plan defines them, so `LIVE_KEYS` is unchanged.
- **Snippets cannot close the data frame**: `<<<` and `>>>` are broken up and double quotes become single ones.

### Plan deviations

- The tool also accepts a page range or a unit with the file name (`file#p641-1200`). The plan's signature has no such argument, but without it a partial search would have no way to continue.
- `DocumentCard` was not in the plan's file list. It now names `searchDocument` among the tools.
- `PdfStructureExtractor` names the two closing notes of a block read as constants (`NOTE_TEXT_CUT`, `NOTE_PAGES_CUT`), so the search can tell a read that stopped early from notes that only describe a page.
- `DocumentParts` gained the streamed reader. `DocumentParts.text` assembles a whole range and loads every overlapping part, which a capped scan cannot use.

### Next

- WP-4.5 (large upload) can follow.
- WP-6.2 makes `searchDocument` semantic when an index exists for the root: it returns a `DocumentSearchResult` with `Mode.SEMANTIC`, which the tool already prints and the meter already tags.
- The Platform Operator text (the tool, its limits, `Partial search`) belongs to WP-4.6 together with the rest of phase 4, so `operator-revision.json` is not bumped here.

- **Review follow-up (searchDocument).** Pages a text part had already handed to the scorer before it failed or stopped are now reported as searched, so no passage lies outside the coverage the tool states; an inline read that completed no page searches nothing instead of everything; an unknown page count no longer throws when the coverage is built; and the search limits of `DocumentSettings.of(...)` follow `explicit` rather than the presence of bounds. Tests cover each.

**Review follow-up (coverage).** A page whose text was cut at extraction (now marked in the stored part) and the pages of an unread window are
named as not searched in full instead of counting as searched. A stored part larger than the whole scan limit is skipped and named,
so the answer no longer offers the same page range again.

**Review follow-up (coverage, second round).** Pages of a stored part that is skipped as too large stay open for a later part that holds them;
at the scan limit the result names the page to resume from instead of deriving it from the covered pages. Window outcomes are checked against
the scan parts on every stored search: an unread window is not opened (a later part may hold its pages), an unreadable part's pages and pages
with no recorded outcome are named as not searched in full. In the inline read, a page that alone exceeds the allowance is named as such and
the next range starts after it; a page that only reaches the allowance counts as searched.
