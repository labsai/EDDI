## 🔒 fix(ingestion): limit the time and memory one file in a knowledge base can take (2027-01-01)

**Repo:** EDDI (`fix/ingestion-hostile-file-bounds`)

Two findings of the security review, both proven on a running 6.8 image with the default settings.

### What was wrong

- **A 400-byte TIFF ended the process.** The JDK's TIFF reader allocates a Deflate strip by the length the file claims
  (2 GiB), and the image runs with `-XX:+ExitOnOutOfMemoryError`. After the restart the same document was claimed again
  without an attempt counted, so it did so again. Between crashes the dead run held its source for its whole time budget
  plus 15 minutes: deleting the file, purging and running all answered `409`.
- **A 250 KB `.docx` or `.pptx` held a thread for as long as its author liked.** Each word of `mc:Ignorable` was looked up
  against every namespace declaration in scope, and the Word and PowerPoint extractors had no deadline. Ingestion parsed
  on the run's virtual thread, so four such files took all four carrier threads and no chat turn was answered for 14
  minutes, with the health checks green. 26 concurrent uploads filled the heap.

### What changed

- **A TIFF is read by a directory EDDI writes** (`ImageHeaderGuard`), of the fields it knows, each checked against the
  file. A first version of this fix checked the file's own directory, and a review got past it by stating the size under
  another tag, which the JDK falls back to. Four more claims of the same kind are closed: a BMP wrapping a JPEG or PNG, a
  TIFF of 17 to 31 bits a sample, a PNG of 100,000,000 × 1 pixels, and a JPEG of thousands of passes. The last also
  applies to JPEGs from PDFs read in chat.
- **Each extraction has a budget** (`ExtractionBudget`): time; what it keeps, charged as it is read whatever it is for;
  and what its thread allocates, in proportion to the file. Found by the same review: 2 KB of Word whose names repeat a
  500,000-character namespace address (5 GB), and a 65,000-character folder times 20,000 relationships (1.3 GB).
- **HTML is parsed into a tree of at most 128 MB** (`BoundedHtml`) and keeps to the deadline; 24 MB of `<p>x` took 54 seconds
  and over 750 MB.
- **A file over a limit is refused whole.** The caps of the first version made an oversized `styles.xml` count as no styles,
  which showed the text it hides.
- **Parsing runs on `ExtractionPool`**, one to four platform threads per node by processors and heap: text extraction,
  telling Office formats apart, image decoding, and the parsing of crawled pages and sitemaps. It is interrupted when the
  run's time is up, the source is purged or taken over, the upload's client hangs up, or the server shuts down.
- **Uploads are admitted four files at a time per node**, before their bytes are loaded, two for one user; `429` with
  `Retry-After` when there is no room.
- **A run lost while it worked on a document costs that document an attempt** (`IngestionWorkQueue.startWork`, a new
  `work_started` column on PostgreSQL and field on MongoDB). After `eddi.rag.ingestion.work.max-attempts` it is parked with
  the reason, and each loss is logged with the document's name.
- **A run holds its source on a 5-minute lease** renewed every minute by the heartbeat maintenance claims already had,
  so a crashed run blocks its source for 5 minutes at most.

### Design decisions

- TIFF stays. Writing the directory anew leaves nothing in it that was not checked, and unlike refusing unknown fields it
  keeps the many scans that carry private ones. JPEG-compressed TIFFs are refused, because the JPEG inside has a header of
  its own.
- An allocation limit stands behind the single caps, because a list of fields to check misses the one nobody thought of.
- Left open: an upload being checked and a crawled page have no row to count a crash on. Only the limits protect there.
- The row is marked when processing starts, not when it is claimed: a run claims 20 documents at a time, and the other 19
  are not to blame.
- One pool for runs and uploads, with fixed sizes like the page renderer's: its size is also the memory bound.

**Files:** [`ImageHeaderGuard.java`](../../src/main/java/ai/labs/eddi/modules/ingestion/media/ImageHeaderGuard.java),
[`ExtractionBudget.java`](../../src/main/java/ai/labs/eddi/modules/ingestion/extract/ExtractionBudget.java),
[`BoundedHtml.java`](../../src/main/java/ai/labs/eddi/modules/ingestion/extract/BoundedHtml.java),
[`ExtractionPool.java`](../../src/main/java/ai/labs/eddi/modules/ingestion/extract/ExtractionPool.java),
[`MarkupCompatibilityReader.java`](../../src/main/java/ai/labs/eddi/modules/ingestion/extract/MarkupCompatibilityReader.java),
[`IngestionPipeline.java`](../../src/main/java/ai/labs/eddi/modules/ingestion/IngestionPipeline.java).
Docs: [rag.md](../rag.md), [security.md](../security.md), [upgrading-from-6.5.md](../upgrading-from-6.5.md).

## 🔒 fix(ingestion): limit what PDFBox builds out of one PDF, in chat too (2027-01-02)

**Repo:** EDDI (`fix/ingestion-hostile-file-bounds`)

Found by the review of the entry above, and older than it.

### What was wrong

- **A 64 KB PDF ended the server**, and any signed-in chat user could send it: the page count at chat upload was enough. The
  limits were on unpacked bytes, and PDFBox makes about 90 bytes of the two bytes `[]`.
- Looking for more of the kind found files of about 1 KB that did the same: a font's widths for two billion glyphs, a
  Type 1 font announcing two billion subroutines, and nine million saved graphics states. Also character maps of ranges,
  TrueType fonts with one table named thousands of times, and compact fonts with thousands of private parts.
- The deadline was looked at between drawing instructions only, and a page could make PDFBox log a million lines.
- With `visibleTextOnly`, a Word file with damaged styles was read as one without, which showed the text they hide.

### What changed

- **`PdfStructure` charges every object its memory while it is read**, at most 256 MB for a document or an eighth of the heap.
  It is asked at each place PDFBox starts to parse, all inside `BoundedPdfLoader`, so every reader has it.
- **`PdfFontGuard`** checks font programs. A hostile one is not used, and the text is still read.
- **The deadline holds inside an instruction**, and PDFBox logs 50 lines at most about one document.
- **Every PDF is parsed on a bounded pool.** Chat has one of its own, `ExtractionPool.interactive()`, so that it does not
  wait behind knowledge bases.
- **A Word file whose styles cannot be read is refused** where hidden text must stay out, also when it names a styles
  part that is not there.
- The web page reader tool parses under the limits of crawled pages.

### Design decisions

- The charge is by character, inside strings and inline images too. A second parser that disagreed with PDFBox by one
  byte could be made to overlook the rest.
- What a stream's bytes are for is decided by which PDFBox class asks for them, not by what the stream says of itself.
- PDFBox keeps every name and instruction any file ever used. Both tables are emptied past 50,000.
- Known limits: a TIFF with its own YCbCr coefficients, reference levels or colour profile is shown in slightly other colours,
  since those fields are not passed on. The HTML of a mail is limited to 2 million characters only, which can take 85 MB.

**Files:** [`PdfStructure.java`](../../src/main/java/ai/labs/eddi/modules/ingestion/extract/PdfStructure.java),
[`PdfStructureReader.java`](../../src/main/java/ai/labs/eddi/modules/ingestion/extract/PdfStructureReader.java),
[`PdfFontGuard.java`](../../src/main/java/ai/labs/eddi/modules/ingestion/extract/PdfFontGuard.java),
[`PdfLogLimit.java`](../../src/main/java/ai/labs/eddi/modules/ingestion/extract/PdfLogLimit.java),
[`BoundedPdfLoader.java`](../../src/main/java/ai/labs/eddi/modules/ingestion/extract/BoundedPdfLoader.java),
[`ExtractionPool.java`](../../src/main/java/ai/labs/eddi/modules/ingestion/extract/ExtractionPool.java).
Docs: [rag.md](../rag.md), [security.md](../security.md), [upgrading-from-6.5.md](../upgrading-from-6.5.md).

## 🔒 fix(ingestion): bound what PDFBox makes of a PDF's objects, not only the objects (2027-01-02)

**Repo:** EDDI (`fix/ingestion-hostile-file-bounds`)

A third review ended a server of 2304 MB with five more small PDFs, the smallest 771 bytes. The objects were counted; what
PDFBox builds from them was not.

### What changed

- **A page pays for each resource it uses** (`PdfResourceUse`): before an instruction that makes PDFBox build a font, a colour or a
  drawing state, everything that resource reaches is charged, again for each resource that reaches it. Forty fonts over one
  list cost forty lists.
- **Lists that cannot be long are refused:** `/Widths` and `/Differences` past 4,096 entries.
- **Sizes a file states are checked before PDFBox allocates by them:** sampled functions, inks, profile components, the indexes of
  compact fonts, the parts of Type 1 fonts, the codes of character maps, maps of glyphs.
- **Glyph programs are followed before they are written out** (`PdfGlyphPrograms`). Forty subroutines that call each other twice
  took any heap, also in text extraction. Found while looking for more of the kind, like the clip, the dash pattern, the
  article threads and the overlapping character maps.
- **The renderer draws less:** no shadings of triangles or patches, no annotations without a picture of their own, no clips of
  text, and the box around a clip of more than 300 parts. A page with a colour that cannot be built is not rendered.
- **Page slices are saved without object streams.** To pack them, PDFBox lists what the pages reach once for every way that
  leads there, which thirty small objects can make a billion.
- **Vector figures are found from shapes alone.** That pass no longer builds fonts and colours.
- **The limit per user on the chat's PDF threads holds inside tools and cascade steps**, which run on threads the log context
  does not reach.
- A page count over 10,000, which a file may simply claim, is stored as 10,000 at chat upload.
- Every hostile file is now read all ten ways EDDI opens a PDF, the renderer, slices and windows included, in `PdfHeapTest`.

### Left open

- **The bound is a best effort against a parser EDDI does not control.** The kinds of file known to fill the heap are closed; a new
  one can still do it. The lasting fix is to read untrusted files in a separate process with a small heap of its own, so that
  running out of memory ends that process and not the server. It is a project of its own.
- Two users together can hold both chat PDF threads; on a 1 GB heap one can.

**Files:** [`PdfResourceUse.java`](../../src/main/java/ai/labs/eddi/modules/ingestion/extract/PdfResourceUse.java),
[`PdfGlyphPrograms.java`](../../src/main/java/ai/labs/eddi/modules/ingestion/extract/PdfGlyphPrograms.java),
[`PdfFontGuard.java`](../../src/main/java/ai/labs/eddi/modules/ingestion/extract/PdfFontGuard.java),
[`DeadlinePageDrawer.java`](../../src/main/java/ai/labs/eddi/modules/ingestion/extract/DeadlinePageDrawer.java).
Docs: [security.md](../security.md), [rag.md](../rag.md), [document-handover.md](../document-handover.md).

## 🔒 fix(ingestion): count a PDF's pages without reading its strings, and its text by characters (2027-01-02)

**Repo:** EDDI (`fix/ingestion-hostile-file-bounds`)

- **The page count at chat upload reads the page list only.** It also read the title, author, subject and creator, which can all
  name one string of 60 MB. Each became a copy of 120 MB, and a 62 KB file ended a 1 GB server.
- **A short field is cut before it becomes text** (`PdfStrings`): the document information, outline titles, named destinations and the
  names of embedded files. Twenty file names that shared one string did the same.
- **A page slice leaves out the document information**, and is refused when its pages hold a string of more than 4 MB, which PDFBox
  would write out in several copies.
- **The text limit counts characters as they are written.** One code may stand for 250 characters and U+FDFA is written out as 18, so
  a file of 1 KB ended a 2304 MB server. A replacement text (`/ActualText`) shared by many glyphs counts for each of them.
- **Found in review:** width ranges, ranges of character maps and the starts of an encrypted font part are judged before they are
  expanded in every spelling PDFBox accepts, and a CID font's subroutines are no longer copied for each glyph.
- **A file counts for its user until its thread is free,** not until the caller stops waiting. Pages of a document job that could not
  be read because all threads were busy are given back to the user's daily count.
- A crawl no longer waits for a parser past its own time. An upload looks again whether its time is up and its client still there once it
  has a slot, and a run that lost its claim on a document does not fetch it.
- What follows the end of a JPEG (the video of a motion photo) is not counted as scans, and an image drawn many times on a page is charged
  for its colour function once.
- Left open, to follow: a note on a rendered page whose form values are not in the picture. Nothing tells the reader today.

**Files:** [`PdfStrings.java`](../../src/main/java/ai/labs/eddi/modules/ingestion/extract/PdfStrings.java),
[`BoundedTextStripper.java`](../../src/main/java/ai/labs/eddi/modules/ingestion/extract/BoundedTextStripper.java),
[`AttachmentTextExtractor.java`](../../src/main/java/ai/labs/eddi/modules/llm/tools/impl/AttachmentTextExtractor.java).
