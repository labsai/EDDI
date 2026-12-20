## Embedded audio: review fixes (2026-12-18)

Repo: EDDI, branch `feat/doc-embedded-audio`.

- `PdfEmbeddedFileCollector`: the first read of an embedded audio file now honours the per-file and the unit-wide decode bounds, not only the thread budget, so a complete file over either bound is no longer stored whole.
- A damaged or cut-short Flate stream is no longer treated as a complete file: it becomes a `DAMAGED` placeholder and the page text and other files are kept.
- The Flate loop checks the deadline at the top of every iteration.
- `ReservedPrincipalsTest`: the `audio:` prefix is the derived-blob unit id of a stored clip (like `image:`), classified as not a principal.
- Docs: `audio.*` defaults listed in the configuration reference; the 64 KB claim is qualified to the collector.
- Forwarding: audio whose estimated tokens (seconds x tokens-per-audio-second, unknown length counting as audio.maxDurationSeconds) would take a part past split.maxUnitTokens is not sent; it appears as a note with its duration and size. No new config. Tests added for each fix.

## Embedded audio: merge with main, name-tree duplicates (2026-12-19)

Repo: EDDI, branch `feat/doc-embedded-audio`.

- Merged `origin/main` (rendered pages and tables, personal-library memory cards). `BlockOptions` now carries images, audio and renders; `DocumentStructureService.blocks` has one full overload taking both the `audio` and the `tables` block, and the narrower overloads delegate to it. The manifest keeps `embeddedFilesListed` when rendering is disabled for a document.
- `PdfEmbeddedFileCollector`: a stream the `EmbeddedFiles` name tree lists under two names is one file, by stream identity, so it is no longer stored and counted twice.
- Docs: `audio.maxFiles` is described as not a strict quota; whole-PDF forwarding without `AUTO_EXPAND` or `unitForm: BLOCKS` carries no embedded audio.

## Embedded audio: second review round (2026-12-19)

Repo: EDDI, branch `feat/doc-embedded-audio`.

- A read that takes audio no longer returns from the stored text parts: those hold text only, so the audio would have been skipped.
- `DocumentSettings` returns the built-in `embeddedFilesMaxEnumerated` and `estimateTokensPerAudioSecond` for explicit settings, whatever the deployment sets.
- MP3 duration uses the VBRI frame count when present. The manifest leaves an Ogg duration unknown when only part of the file was read, and for a damaged head.
- Only a real embedded stream counts toward the enumeration cap (an annotation naming an external file does not make the listing truncated). Trailing audio is anchored to the last page read.
- Docs: `unitForm` among the default keys, the audio condition of the blocks fallback, and the placement of a file the name tree lists too.
