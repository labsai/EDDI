## feat(ingestion): images in a knowledge base, native and caption vectors, phase M1 (2026-11-23)

**Repo:** EDDI (`feat/ingestion-multimodal-m1`, on `feat/ingestion-change-feed`)

### What changed and why

Phase M1 of `planning/rag-large-scale-multimodal-ingestion-plan.md` (branch
`docs/rag-scale-multimodal-plan`, §7): an upload or Google Drive source can index images. The
product decision (§0, D1) is two vectors per media segment by default — the native image embedding
and the image's caption embedded as text — with a text-only fallback when the embedding model cannot
embed images.

- **Configuration.** `RagConfiguration.multimodal` (`MultimodalSettings`: `enabled`, `modalities`,
  `vectors` as one `MediaVectors.Mode` or a per-modality map, `mediaMinScore`, `companionText`) and
  `IngestionSettings.media` (`MediaSourceSettings`: `enabled`, `modalities`, `maxMediaBytes`,
  `acknowledgeProviderProcessing`, also required at run time by `modalitiesWithin`). Both off by
  default; `vectors` defaults to `BOTH`. Validation
  refuses `pdfPage`/`audio`/`video` and the audio/video window fields by name, media on a web
  source, a source's media without the knowledge base's, a missing acknowledgement, a text vector
  without a companion model, and `MEDIA` on a model that cannot embed images.
- **Capability.** The run asks the built model (`supportedContentTypes()`) through
  `MultimodalEmbeddingModel.over(model)`; save-time validation and the Manager use the same rule from
  the configuration (`MultimodalSettings.declaredNativeModalities`, mirroring langchain4j's
  `GoogleAiEmbeddingModel`: `gemini` with a model name containing `embedding-2`).
  `MultimodalSettings.effectiveMode` falls back to `CAPTION` without native support, and to skipping
  without a companion model either. `embedMedia` refuses a modality the model does not support.
- **Segmentation** (`modules/ingestion/media/`). `ImageSegmenter`: pixel count from the `ImageReader`
  header before decoding (40 MP cap), PNG/JPEG passed through, GIF/BMP/TIFF converted to PNG, over
  3,072 px downscaled to JPEG, WebP refused. `MediaSegment` with a `Locator` (`Whole`, and `Page` /
  `TimeRange` reserved for M2–M4).
- **Pipeline.** `onFile` branches on a media MIME type into `onMedia`; the per-document tail
  (`acceptDocumentCounted`) now takes a `Body` — `TextBody` (the old split) or `MediaBody`
  (`MediaIndexer`: caption via `CompanionTextGenerator`, native vector, caption vector, both entries
  in one `addAll`). `chunkMetadata` is the one metadata builder for text chunks and media entries, so
  a media entry carries the folder chain, knowledge-base id, source key and run id. The segment
  budget counts entries (two per image under `BOTH`) before anything is paid. A throttle on the
  embedding or the companion call defers the work-table row; a permanent caption failure under
  `BOTH` keeps the native entry with the header alone and counts `companionFailed`.
- **Change key.** `versionToken|media:<signature>|<citation>` for media — the citation because the
  header in the entry text names the file, and no store rewrites text in place — computed at the listing
  (`WorkItem.HINT_MEDIA`, set by both connectors) and after the fetch, so an unchanged image is not
  downloaded again and a change to the media settings re-embeds it. A modality the source no longer
  reads keys under the bare version, so the file is fetched once more and its vectors removed.
- **Connectors.** `DriveFormat.IMAGE`, gated by `SourceContext.mediaModalities` (worked out by the
  pipeline, since a connector cannot see the knowledge base) rather than `mimeTypes`; with media off
  an image is the unsupported type it was. The Drive filter signature includes the media modalities
  only when there are any, so existing cursors stay valid. A listing that meets an indexed image on
  a source that no longer reads images queues its deletion (§7.8's scope change), so the change feed
  cannot leave it retrievable until the next periodic listing. `IngestedFileService.upload` takes the
  source's media modalities: an image is stored after the header check, or refused naming
  `settings.media`; a file the extractors read as a document under its name (a `.md` that starts
  with `GIF8`) stays a document.
- **Retrieval.** `RetrievalMerger`, used by `RagContextProvider` and `KnowledgeBaseInspector.search`
  (`/search`, `/evaluate`): per-entry thresholds (`mediaMinScore` for native entries), the folder
  scope, one hit per `mediaSegmentId` (higher score, ties to the text entry), then the cut, fetching
  further (up to 400, never fewer than `maxResults`) when grouping or the scope left too few.
  `RagContextProvider` now searches the store directly instead of through
  `EmbeddingStoreContentRetriever`, sending the query text as well as its vector as the retriever
  did; without media the result is unchanged.
- **State.** `IngestionRun.media` and `IngestionReport.media` (`MediaCounts`: `segments`,
  `companionFailed`, `skipped`) on both stores — PostgreSQL columns `media_segments`,
  `media_companion_failed`, `media_skipped`; MongoDB fields `mediaSegments`, `mediaCompanionFailed`,
  `mediaSkipped` — written by progress and finish, with `IngestionMediaContract` run against MongoDB,
  PostgreSQL and the in-memory double.
- **Manager.** Each upload and Drive source shows its media status (off, blocked and why, or which
  vectors each image gets, including the caption fallback), and run details show the media counts,
  in 11 locales. `lib/media-status.ts` mirrors the backend's rules.
- **Operator.** The operator prompt is at its size budget and is left unchanged; the image settings are described in `docs/rag.md`, which the operator reads on demand.
- **Docs.** `docs/rag.md` → "Media: images", with the Gemini Embedding 2 facts as Google documents
  them and a list of what is not verified.

### Design decisions

- Images only, through langchain4j's `embed(EmbeddingRequest)` and one request per image, so the
  native vector goes through `ThrottledEmbeddingModel` unchanged. The `OutboundHttp` client for PDF
  pages, audio and video is M2's.
- The text-only fallback the plan schedules as "M-fallback" is in M1 for images, because the
  capability check has to do something when the model cannot embed an image.
- No new variant of the sealed `SourceDocument.Content`: media is a `FileBytes` with a media MIME
  type, which keeps the change small in files phase B also touches.
- The companion call is a plain `ChatModelRegistry` model (vault, global variables and allowed hosts
  resolved there), with no tools and the image as data. It is not metered as tenant spend yet; that
  is phase B's.

### What's next

- M2: PDF pages (`GeminiMultimodalEmbedder` over `OutboundHttp`, OCR or the text layer).
- M3/M4: audio and video, after the offsets spike.
- Phase B: count media in the dollar budgets and the store-growth projection; meter the companion
  call. B is likely to bump the operator revision too, so the two land serially.

## fix(ingestion): media review — bounded decodes, owed captions, injection-safe captions, second acknowledgement (2026-11-23)

**Repo:** EDDI (`feat/ingestion-multimodal-m1`)

### What changed and why

An independent review of phase M1 found the image path bounded pixels but not bytes, lost captions
on transient failures, stopped whole runs on a companion throttle, and let captions and titles carry
forged context.

- **`ImageSegmenter`.** A header-only `probe()` from a `MemoryCacheImageInputStream` (no temp
  files); the decoder's format name must match the sniffed type; a 100 MP header cap and a 128 MB
  decoded-bytes cap from the raw type's sample depth (a 16-bit RGBA PNG is eight bytes a pixel);
  large images decoded with `setSourceSubsampling`; at most half the CPUs' decodes at once
  (`DecodeBusyException`, released, not failed). Every image is re-encoded, dropping EXIF, GPS, XMP
  and text chunks, with a JPEG's EXIF orientation applied first (read from the APP1 bytes). WebP is
  refused at the Drive listing and at upload. Bomb tests for a deep-sample PNG, GIF, BMP and TIFF.
- **Uploads** check `maxMediaBytes` first and only `probe()` on the request thread.
- **Companion failures** are classified (`CompanionTextException.Kind`): `TRANSIENT` (5xx, timeout)
  and a quota refusal under `BOTH` store the native entry and record the change key with
  `|caption-pending`, so the next run re-captions; `CONFIGURATION` (401/403, unknown model,
  unbuildable client) fails the run with the reason; `CONTENT` is counted as before. Under
  `CAPTION` a companion quota refusal defers only that document (`CompanionThrottledException`);
  the run is no longer stopped, and later images skip the companion until its quota resets.
- **Native first.** `MediaIndexer` embeds the native vectors before the caption, so a native
  throttle never repays a caption.
- **Injection.** Captions start with a provenance line, lose control characters, and quote any line
  that would open a `### Source:` block; `cap()` strips control characters, line breaks and `]`
  from every title.
- **Cost.** `MediaCounts` gains `captionsPending`, `nativeEmbeds` and `captionCalls` (both stores,
  contract-tested) — the paid calls `costPerThousandSegments` does not price — and `Body.modality()`
  marks what a document embeds, for phase B's budgets.
- **Acknowledgements.** `eddi.rag.multimodal.require-paid-tier-ack` (§9) requires
  `settings.media.acknowledgePaidTier` on save and at run time; `acknowledgedBy` and
  `acknowledgedAt` are stamped by the server and kept across saves. `IngestionSource.mediaModalities`
  refuses media for source types that do not read it, at run time.
- **Retrieval.** Hits are ranked by their margin over their own threshold, not raw score, so native
  and text entries are compared fairly; `eddi.rag.retrieval.max-fetch` makes the fetch cap
  configurable.
- **Drive** skips an image over `maxMediaBytes` from the listing's size, so it is never downloaded.
- **Manager** shows the unpriced media calls and the captions owed; operator revision 136 (89 and 90 on the branch it grew in, renumbered above L's 133 and the email work's 134 and 135).

- *Review round.* The image decode slot is held through canvas creation and encoding. Turning media off clears the indexed version before the vectors go. A Drive source with the change feed is listed in full when the vector mode or the companion model changes. Retrieval keeps fetching while an unseen native hit could still outrank the worst retained text hit.
- *Media counts against the cost ceilings.* An image is priced at `mediaCostPerItemUsd` (default 0.01 USD) per paid call, native embedding or caption, because it reports no token count. The monthly ceiling and the tenant gate check it before the call, and the run's cost counts it after. A Drive image download is capped at the smaller of `googleDrive.maxFileBytes` and `settings.media.maxMediaBytes`; one that grew past it after listing is skipped, not buffered.
- *Review round 3.* The companion model's refusal text no longer reaches run history (a fixed reason does; the provider's answer stays in the log). A media-off cleanup that fails is retried instead of being completed, and a revoked vector-store grant restores the indexed version and reports the refusal. The docs state when a pending Drive caption is retried and how `costUsd` counts media.
