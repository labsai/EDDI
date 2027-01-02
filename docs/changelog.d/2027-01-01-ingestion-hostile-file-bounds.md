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
