## 🔒 fix(ingestion): a small hostile file can no longer stop chat or end the server (2027-01-01)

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

- **Image headers are checked before the JDK reads them** (`ImageHeaderGuard`, used by the upload probe and the run). Going
  through the JDK's readers turned up three more of the same kind, also closed: a BMP wrapping a JPEG or PNG is read into an
  array of the claimed length; a TIFF of 17 to 31 bits a sample sizes a lookup table of up to 2^31 entries; and a PNG of
  100,000,000 × 1 pixels passed the pixel cap and needs over 2 GB for its rows. A JPEG may have at most 100 scans, and a
  decode stops after 60 seconds.
- **Office files** have a cap on listed prefixes (256) and on namespace declarations in scope (1,000), and a deadline
  that is asked while the archive is unpacked, between XML events, and whenever the parser reads on inside one.
- **Parsing runs on `ExtractionPool`**, one to four platform threads per node (half the processors): text extraction,
  telling Office formats apart, image decoding, and the conversion of crawled pages. It is interrupted when the run's time
  is up, the source is purged or taken over, the upload's client hangs up, or the server shuts down.
- **Uploads are admitted four files at a time per node**, before their bytes are loaded; `429` with `Retry-After` when there is no room.
- **A run lost while it worked on a document costs that document an attempt** (`IngestionWorkQueue.startWork`, a new
  `work_started` column on PostgreSQL and field on MongoDB). After `eddi.rag.ingestion.work.max-attempts` it is parked with
  the reason, and each loss is logged with the document's name.
- **A run holds its source on a 5-minute lease** renewed every minute by the heartbeat maintenance claims already had,
  so a crashed run blocks its source for 5 minutes at most.

### Design decisions

- TIFF stays. Every size its reader allocates by is now checked against the file, with JPEG-compressed TIFFs refused,
  because the JPEG inside has a header of its own. Dropping TIFF would have been simpler, but scans are often TIFFs.
- The row is marked when processing starts, not when it is claimed: a run claims 20 documents at a time, and the other 19
  are not to blame.
- One pool for runs and uploads, with fixed sizes like the page renderer's: its size is also the memory bound.

**Files:** [`ImageHeaderGuard.java`](../../src/main/java/ai/labs/eddi/modules/ingestion/media/ImageHeaderGuard.java),
[`ExtractionPool.java`](../../src/main/java/ai/labs/eddi/modules/ingestion/extract/ExtractionPool.java),
[`MarkupCompatibilityReader.java`](../../src/main/java/ai/labs/eddi/modules/ingestion/extract/MarkupCompatibilityReader.java),
[`IngestionPipeline.java`](../../src/main/java/ai/labs/eddi/modules/ingestion/IngestionPipeline.java).
Docs: [rag.md](../rag.md), [security.md](../security.md), [upgrading-from-6.5.md](../upgrading-from-6.5.md).
