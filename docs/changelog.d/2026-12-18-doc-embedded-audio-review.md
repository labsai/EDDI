## Embedded audio: review fixes (2026-12-18)

Repo: EDDI, branch `feat/doc-embedded-audio`.

- `PdfEmbeddedFileCollector`: the first read of an embedded audio file now honours the per-file and the unit-wide decode bounds, not only the thread budget, so a complete file over either bound is no longer stored whole.
- A damaged or cut-short Flate stream is no longer treated as a complete file: it becomes a `DAMAGED` placeholder and the page text and other files are kept.
- The Flate loop checks the deadline at the top of every iteration.
- `ReservedPrincipalsTest`: the `audio:` prefix is the derived-blob unit id of a stored clip (like `image:`), classified as not a principal.
- Docs: `audio.*` defaults listed in the configuration reference; the 64 KB claim is qualified to the collector.
- Forwarding: audio whose estimated tokens (seconds x tokens-per-audio-second, unknown length counting as audio.maxDurationSeconds) would take a part past split.maxUnitTokens is not sent; it appears as a note with its duration and size. No new config. Tests added for each fix.
