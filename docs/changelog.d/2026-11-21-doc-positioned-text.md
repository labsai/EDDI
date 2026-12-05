## ✨ feat(documents): positioned text, the `HEADINGS` split, one `BoundedTextStripper`, `TextBlock`s (2026-11-21)

**Repo:** EDDI (`feat/doc-positioned-text`), work package WP-2b.1 of the PDF documents plan. It builds on WP-2a.4 (`feat/doc-manifest-extractor`). Pure extraction: no store, no configuration, no wiring, nothing user-visible yet.

### What changed and why

- **One `BoundedTextStripper`** (`modules/ingestion/extract/`). `PdfTextExtractor` and `AttachmentTextExtractor` each had a private `PDFTextStripper` subclass with different bounds. They are now one public class, so a bound added there holds for every path a PDF's text takes. `chargePageContents` moves into it as well.
  - The `Instant` constructor keeps the ingestion behaviour: a deadline shared with the pre-scan, a glyph allowance set per page through `allowGlyphs`/`pageWasCut`, and an `UnreadableDocumentException` ("took too long").
  - The `(maxOperators, Duration[, maxGlyphs])` constructors keep the attachment behaviour: an operator cap, one glyph allowance for the whole extraction, and a sticky `IOException("Refused: …")` that `getText` raises again when PDFBox has swallowed it inside a form `Do`.
  - Unified: the deadline is checked every 256 operators and the interrupt flag on every operator, on both paths.
  - The text both extractors return is byte-identical before and after the fold. This was checked on every `PdfFixtures` document, at four character caps, for whole documents and page ranges.
- **Positions.** With a `LineListener` set, the stripper also reports every laid-out line: page, text, left and right edge, top (above the baseline), font size as rendered (the text rendering matrix's vertical scale) and its runs of glyphs, split wherever a gap of half an inch opens. The listener only observes; `getText` returns the same text with or without one.
- **`PageLayout`** (pure) reads one page's lines:
  - the body size, which is the median font size of its characters;
  - headings, meaning a short line (≤ 100 characters, with a letter, counted by code point so supplementary-plane scripts qualify) set ≥ 1.2× the body size;
  - columns: two groups of left edges at least half an inch apart, each with a quarter of the lines, the left group ending before the right begins. A line whose runs of glyphs are each at least two inches wide counts once per run, so columns a file writes row by row (PDFBox lays both entries of a row out as one line) are found too, while a contents page's page numbers or a form's keys are not taken for a column;
  - reading order: top to bottom, and left to right among lines at the same height.
- **`SplitStrategy.HEADINGS`** now cuts at headings found by font size instead of meaning `AUTO`.
  - Levels group sizes within 5 % of each other. The first level, largest first, with headings on two or more pages makes the chapters, and the level below makes their parts.
  - A larger heading on one page only, such as a title page's title, starts nothing.
  - Chapters are placed exactly like outline entries (front matter, one per start page, whole pages).
  - Fewer than two chapters means the document is cut into page windows, with a warning.
- **`AUTO` is now outline → headings → pages.** It says which one it fell back to, and a document without text is still cut by pages.
- **Multi-column pages** are read in plain top-to-bottom order, and the manifest names those pages in a warning. Page measurement, heading detection and column detection share one text-layout pass (PDFBox may still inflate a page's content stream a second time after the decode budget has charged it).
- **`PdfStructureExtractor.blocks(pdf, unit, options, limits)`** returns a unit's text as `TextBlock`s in `Block.READING_ORDER`: a heading is a block of its own and consecutive body lines form one block.
  - **Bounds:** the same defences as `manifest`, through one shared scaffold. That is the pre-scan, a decode budget armed for the read and checked afterwards, the `StackOverflowError` boundary and the page-tree checks.
  - **Caps:** at most `maxParts` pages and about `maxCharacters` characters. A closing note says when either cut the unit short.
  - **Mid-page start:** a top-level unit whose title heading stands below other text on its first page gets a leading note. It names the heading where the unit starts and the heading above it on that page, if there is one. The unit starts at the first heading on the page that names it, so a page that opens with the title and repeats it lower down gets no note. Parts get no note: the first part of a chapter starts above its own heading, where the chapter starts, and `blocks()` cannot see the chapter's title.
  - **Refusal:** a unit whose pages are not in the file is refused.
  - **`BlockOptions`:** has no switches yet. Image, table and audio switches arrive with their extraction.
- **`SplitConfig.RULES_VERSION` 1 → 2**, which changes every `hash()`. The same configuration now cuts outline-less documents differently, so a manifest or unit label from the old rules must not be reused.
- **`PAGES` and `OUTLINE` skip the heading search.** Neither cuts at headings, so the page scan only measures pages and looks for columns for them.
- **Fixtures:** `PdfFixtures.twoColumnRowByRow()`, `contentsPage()` and `repeatedHeading()` (review follow-ups), and `PdfFixtures.headingsOnly()` (six pages structured by font size alone, chapter headings scaled by the text matrix, one chapter starting mid-page) and `PdfFixtures.twoColumn()` (two columns written right column first).

### Design decisions

- **The plan's `MANIFEST_VERSION` is `SplitConfig.RULES_VERSION`.** WP-2a.4 already folds a rules version into `split.hash()`, which keys the manifest cache and travels with a unit label. A second constant would have had to be kept in step with it.
- **The fold keeps two refusal styles in one class.** The ingestion path's tests and messages expect an unchecked `UnreadableDocumentException`. The attachment path's tests and wording expect an `IOException` naming the bound. Both are kept, and everything else is shared.
- **Headings are found on the measured pages only**, the first `maxParts`, like the estimates. Past those, a long document has no headings, and the existing warning says those pages were not measured.
- **A mid-page note only for the start of a unit.** By the partition rule, a page belongs to the unit that starts on it, so the end of the previous unit is the only text that can be out of place.
- **Font size is the text rendering matrix's vertical scale, not `TextPosition.getFontSizeInPt()`.** The latter reported a 17.5 pt heading as 17 pt, which put headings meant alike into different levels.
- **The listener reports the right edge as well as the left (`xEnd`)**, which the plan's `(text, y, fontSize)` did not include: column detection needs it to tell columns from indented paragraphs.

### Merged with `main` (2026-12-03)

`main` had hardened the old inner stripper and `PdfStructureExtractor` meanwhile (#1475, #1530). Each fix now lives in the shared `BoundedTextStripper` or in the restructured extractor:

- **One pass over the page tree.** `BoundedTextStripper.readPages` reads a range of pages in one `writeText`, asking a visitor for each page's glyph allowance and handing it each page's text as the page ends; `measurePages` is built on it. The manifest's page scan (estimates, headings and columns together) and `blocks()` both use it, so neither visits the whole page tree once per page. Lines end in `\n` on every host.
- **Marked content.** A page cut at its glyph allowance has its open marked-content sequences closed, so a pending `/ActualText` does not swallow the next page.
- **Deadline.** Checked before every page in a one-pass read, and once more after the work of `manifest` and `blocks` finishes, so a read the deadline overtook in its last step returns nothing.
- **Cross-reference cap and named destinations.** `BoundedPdfLoader` in the text and attachment extractors and the charged, cursor-walked name tree came over from `main` unchanged.

### Review follow-up (2026-12-05)

- `PageLayout.Line` checks its run edges come in pairs (an odd count or `null` is refused at construction), and `addSpans` reads a pair only while both edges exist. `BoundedTextStripper` always reports pairs, so no layout changes; the check makes the invariant the column test relies on explicit instead of an `ArrayIndexOutOfBoundsException` waiting for a new caller. Test: `PageLayoutTest.segmentsComeInPairs`.

### Not done here

- **`docs/document-handover.md`** ("split strategies") is created by WP-2a.6, which is not on this branch. Its `HEADINGS` and `AUTO` text is left for that page.
- **Nothing calls `blocks()` yet.** WP-2b.3 assembles blocks into model content.

```decision-log
| 2026-11-21 | `SplitStrategy.AUTO` resolves outline → headings (font size) → pages; `SplitConfig.RULES_VERSION` 2 | WP-2b.1: documents without an outline are cut at chapters, not page windows; the rules version keeps 2a manifests and labels from being reused | A separate `MANIFEST_VERSION` constant beside `RULES_VERSION` |
```
