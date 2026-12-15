## ✨ feat(documents): a part's embedded images in its blocks — filters, captions, IMAGE blobs, JBIG2 (2026-12-04)

**Repo:** EDDI (`feat/doc-image-filters`), work package WP-2b.2b of the PDF documents plan, into `integration/pdf-documents-wave3`. It builds on WP-2b.2a (`PdfImageCollector`, `ImageNormalizer`) and WP-2a.5a (`DocumentStructureService`, selectors). Nothing reads a part as blocks yet — WP-2b.3 wires the blocks into what a model receives — so nothing changes for users until then; the `images.*` keys can be saved now.

### What changed and why

- **`PdfStructureExtractor.blocks`** takes a part's embedded images when `BlockOptions.images()` is set, through the new `UnitImages`:
  - The part's images are listed once without decoding. Each is placed in reading order at its top: before the first text block that starts below it, never before the note that opens a chapter mid-page. Block `order` is renumbered from 0 after the merge.
  - Images are left out without decoding when they are under `minEdgePx` on an edge, rules (one edge more than 20 times the other) or repeated across the document (`ImageFilters`).
  - Past `maxPerUnit` the rest become placeholders, undecoded. A stream drawn twice is decoded once.
  - Each encoded image goes to an `ImageSink` at once, so a part's images are never all held in memory, and the extractor still stores nothing.
  - A kept image is an `ImageBlock` with its caption. An image the normalizer refuses, or the sink does not keep, is a placeholder `TextBlock` saying why.
- **`PdfStructureExtractor.imageCensus`** lists every image of the first 500 pages without decoding. It hashes each image stream's raw bytes once, by stream identity, so a logo drawn on 5,000 pages is read once. It finds the **repeated** images: on at least 2 pages and on more than 30 % of them, so on a one-page document nothing is repeated. It also counts each page's figures.
- **`CaptionFinder`** takes as caption the nearest line within 36 pt below or above the image that overlaps it horizontally and starts with `Figure|Fig.|Abb.|Abbildung|Table|Tabelle|Chart`, not followed by a letter. The plan's `…\b` would not have matched "Fig. 3" or "Abb. 2", because there is no word boundary between a full stop and a space. The caption is cleaned of control and formatting characters and cut to 300 characters. It is data: never in a log, metric tag, file name or warning.
- **`DocumentStructureService.blocks(selector, conversationId, split, images)`** returns `UnitBlocks`: the blocks, a side map `imageId → storageRef` for server code, and error sentences for `attachments:errors`.
  - Images are stored with `storeDerived(Kind.IMAGE)` under `unitId = image:<imageId>:<maxEdgePx>`. The root's owner owns them and its lineage deletes them, so erasure needs no new participant. A later call finds them again. Identical bytes de-duplicate in the store, so two draws of one image resolve to one blob.
  - These refusals become a placeholder and an error, never a failed turn: `AttachmentDerivedCapException`, `AttachmentQuotaExceededException`, other store failures, and `eddi.documents.images.max-per-document`.
  - The first call with images on runs the census and writes it into the manifest: the new `DocumentManifest.repeatedImages` (`null` = not counted yet) and each unit's `imageCount`. It persists the manifest again and refreshes the cache. Calls without images never pay for the census. A census that fails is recorded as counted with nothing repeated and a warning, so a hostile file costs that pass once, not on every read.
  - `maxPerUnit` is capped by the per-document cap, and `maxEdgePx` at 4096.
- **JBIG2** is decoded by `org.apache.pdfbox:jbig2-imageio` **3.0.5**: Apache-2.0, no runtime dependencies, the plan's Q4 default, verified with a real decode under PDFBox 3.0.8. JPEG 2000 stays a placeholder.
  - The decoder sizes its bitmaps from the stream's segment headers, not the dictionary, so a new **`Jbig2Guard`** walks those headers first, without decoding. It admits only generic and generic-refinement regions on one page that matches the dictionary, with every region inside the page and the page plus its regions within the decode budget and at most four pages' worth of pixels.
  - Symbol and text regions, patterns, halftones and custom tables size their bitmaps inside coded data. They are refused as unsupported, so symbol-coded JBIG2 stays a placeholder.
  - No registered reader means unsupported, never an exception. The reader is looked for again once (`ImageIO.scanForPlugins`) in case the registry was initialised from another class loader.
  - The plugin registers JVM-wide through the service loader; in `src/main` only PDFBox's `JBIG2Decode` filter asks Image I/O for JBIG2.
- **Config.** `LIVE_KEYS` gains `images.mode`, `images.maxPerUnit`, `images.maxEdgePx` and `images.minEdgePx`, so their operator defaults `eddi.documents.defaults.images.*` apply. `EffectiveDocumentsConfig.Images.mode` now defaults to `null`: absent means no image. `DocumentSettings.imagesMaxPerDocument()` reads `eddi.documents.images.max-per-document` (300).
- **Metrics:** `eddi.document.images.extracted{origin}` and `eddi.document.refused{reason}`. Tags are enum names only. Both are in `docs/metrics.md` and on the Full Metrics Reference dashboard.
- **Docs:** `docs/langchain.md` → Images in a document's parts; `docs/configuration-reference.md`; `docs/security.md` → PDF Image Bounds (JBIG2 row, residuals); `docs/metrics.md`. `docs/document-handover.md`, which the plan names, does not exist on this base (WP-2a.6), so the user documentation went to `langchain.md` next to the delegation keys.
- **Tests:** `Jbig2GuardTest`, `CaptionFinderTest`, `PdfStructureExtractorImagesTest`, `DocumentStructureServiceImagesTest`, and additions to `ImageNormalizerTest` (a real JBIG2 decode; a header bomb refused before the decoder), `EffectiveDocumentsConfigTest` and `DocumentsConfigValidatorTest`. The fixture is `PdfFixtures.figures(n)`. `InMemoryAttachmentStore.listDerived` is implemented.

### Decisions

```decision-log
| 2026-12-04 | `documents.images.mode` resolves to null when absent, and null takes no image; operators turn images on with `eddi.documents.defaults.images.mode=EMBEDDED` | WP-2b.2b's acceptance requires that an absent mode extracts nothing, and the enum has no off value | Defaulting to `EMBEDDED` as the design JSON shows (images on for every agent); adding an `OFF` enum value (a WP-0.1 contract change for no gain) |
| 2026-12-04 | The repeated-image census runs on the first blocks call with images and is stored in the manifest (`repeatedImages`, unit `imageCount`); null means not counted yet | The manifest key holds only the split, and callers that never take images must not pay for a second pass over every page | Running the census in every `manifest()` call; a `STORED_VERSION` bump (old manifests stay valid as "not counted") |
| 2026-12-04 | JBIG2 decodes through `jbig2-imageio` 3.0.5, admitted only for generic and refinement regions after `Jbig2Guard` walks the segment headers | The decoder allocates bitmaps from the stream's own headers, which the dictionary check never sees | Admitting all JBIG2 (a dozen header bytes can ask for gigabytes); symbol dictionaries and text regions (their bitmaps are sized inside arithmetic-coded data and cannot be bounded before decoding); shipping without the codec |
```

### Merge with main

Main gained the document tools (`structure`, `split.*`, `toolsMaxReadsPerTurn`) while this branch gained the image keys: both sets are live in `DocumentsConfigValidator.LIVE_KEYS`, in `DocumentSettings`, and in the documents pages.

### What's next

WP-2b.3 assembles the blocks into a model's content (`DocumentContentAssembler`), loads the `IMAGE` blobs through `UnitBlocks.imageRefs()`, writes `UnitBlocks.errors()` into the turn's `attachments:errors` and adds `extractDocumentImages`. WP-2b.5 adds the image keys to the Manager.
