## 🐛 fix(documents): reading order, figure hints and message polish for the document tools (2026-12-19)

**Repo:** EDDI (`fix/documents-read-polish`) — findings F2, F4, F5 and F6 of the 2026-12-19 pre-release test of the PDF document tools.

### What changed and why

- **`readDocumentUnit` reads in reading order (F6).** It used the content-stream order of `PDFTextStripper`, while the "text and figures in reading order" part form orders each page's lines with `PageLayout.readingOrder`. A generated PDF that draws a table's bottom row first therefore reached the model in two orders depending on the path. `BoundedTextStripper.getTextInReadingOrder` collects the lines `getText` lays out (every operator, glyph and deadline bound unchanged) and orders each page with the same `PageLayout.readingOrder`; `AttachmentTextExtractor.extractPdfTextInReadingOrder` is the page-range read on top of it, and `readDocumentUnit` uses it. The plain-text part form (`AttachmentForwarder.rangeText`) and the whole-file text keep the stream order they had in 6.7.x.
- **Figures in `listAttachments` (F4).** An extracted figure was listed with "read it with readDocumentUnit", which refuses it. A recorded `image/*` entry now says no tool reads it as text and that it is handed on by its name (and may be shown on a later turn). `readDocumentUnit`/`describeDocument` given a figure's name answer that it is an image to hand on, instead of "Name a unit of 'report.pdf'".
- **An unknown enum name names the accepted values (F2).** `documents.structure: "MAYBE"` was refused as "not available in this version", which tells the operator to wait for an upgrade. A name outside the design on a key that has values available now reads "… has unknown value 'MAYBE' (accepted in this version: AUTO_EXPAND, OFF, ON_DEMAND)". A name the design knows but this version has not shipped (`library.scopes: team`), and every key with no available value, keep the "not available" refusal. The Manager's field matching keys on the path, so it still places the message.
- **Message nits (F5).**
  - Refusals spliced into a sentence no longer end in ".." ("… could not be read as a PDF.."): `StringUtilities.endSentence` at the six sites that append a period to an exception message (`DocumentTools`, `DocumentImageTools`, `AttachmentContextExtractor`, and the two forwarder notes).
  - A single page is named `report.pdf — p.7`, not `p.7–7` (`ConversationListing.partName`). The selector still carries `7-7`.
  - The "Files shared earlier" reminder names a file once, however many turns sent it or a part of it (keyed by storage reference, so two files of the same name are both named).
  - The deploy-time WARN for a clamped or ignored `documents` value names the LLM configuration's URI (id and version) before the task id: a deploy has no agent in the log context, and a task id such as `openai` is shared by many agents.
- `DocumentToolsProvider` Javadoc: `extractDocumentImages` is assembled for `images.pageRender` or `tables.image` too, not only `images.mode`.

**Docs:** [`document-handover.md`](../document-handover.md) (reading order, one-page name, figures are not text), [`langchain.md`](../langchain.md) (what the clamp WARN names). No operator change: the prompt's "not available" sentence stays true, and the new refusal explains itself.

**Tests:** `DocumentToolsReadingOrderTest` (bottom-up rows read top to bottom, matching the blocks; `p.7`; no ".."), `DocumentImageToolsTest` (figure lines in `listAttachments`, `readDocumentUnit` on a figure), `DocumentsConfigValidatorUnknownValueTest`, `AttachmentForwarderTest` (reminder dedupe), `ConversationListingRecordedTest`, `LlmTaskDocumentsConfigTest`, `StringUtilitiesTest`.
