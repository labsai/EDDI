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
