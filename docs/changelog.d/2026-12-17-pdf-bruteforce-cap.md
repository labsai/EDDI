## 🔒 fix(documents): hold PDFBox's brute-force repair scan to the cross-reference cap (2026-12-17)

**Repo:** EDDI (`fix/pdf-bruteforce-cap`)

### What changed and why

`BoundedPdfLoader` counts every entry PDFBox hands its cross-reference resolver, caps the resolved table, and
totals the `/N` of every object stream. One collection was still left out: the repair parser (`BruteForceParser`)
scans the whole file for `N G obj` markers and keeps them in its own map. That scan runs not only when a table is
broken. An intact file starts it the first time a page names an object the table lacks, by which time the resolver
has been discarded, so that path was never refused at all. A 20 MB file of distinct `N 0 obj` markers with a valid
table and one dangling reference loaded and held about 153 MB of heap.

- **Marker pre-count** (`BoundedPdfLoader.countRepairMarkers`): before a lenient parse, one pass over the bytes
  counts the markers the scan can store an entry for. For its object map that is `obj` after a whitespace
  byte (never the one in `endobj`). For its lists of table offsets, counted apart, it is `xref` after whitespace
  (never the one in `startxref`) and `/XRef`. A file with more than the cap (500,000) of either is refused with the
  existing message. The two are counted apart because a valid file's own `xref` keyword would otherwise make it count
  one more than its objects. The pass reads to end of file and fails if it read fewer bytes than the source holds, so
  a short read on the windowed reader's file-backed source cannot under-count.
- **Not in the count:** the repair also adds the objects that object streams list to its map. They have no marker;
  the existing `/N` total bounds them, so the map can reach about twice the cap (980,006 entries and about 73 MB in
  a standalone check with 490,000 of each), not more.
- **Strict mode is not counted:** every `BruteForceParser` call site in PDFBox 3.0.8's `COSParser` is behind
  `isLenient`.
- **Measured** (standalone harness, PDFBox 3.0.8, against #1530's loader, whose handling of this map main has not
  changed): the 20 MB dangling-reference file went from loading, with 153 MB held and a 307 MB peak, to being
  refused in 76 ms with a 24 MB peak. The same markers with no table were refused before too, but only after a
  323 MB peak; now in 92 ms. Under the cap, a full rebuild of 481k objects still holds about 170 MB. That fits
  a 256 MB heap with little room and is what the 500,000 cap itself allows.
- **Tests** (`BoundedPdfLoaderTest`):
  - marker soup behind a dangling reference: refused at cap 20, loads at 100, and fails without the fix;
  - exact marker counts, including one straddling the read buffer;
  - for each of the 256 bytes before `obj`, the count compared with PDFBox's own scan, which fails if form feed is
    dropped from the whitespace set;
  - a randomised comparison with PDFBox's scan, and one for its list of `xref` offsets;
  - strict mode skips the count, and a source that ends early is an error.
- **Docs:** [security](../security.md#uploaded-pdfs-cross-reference-entries) replaces the "bounded by the file's
  size" paragraph.

### Design decisions

- A byte count rather than replacing the repair parser: `COSParser.bruteForceParser` and its getter are private.
- Same cap, and one behaviour change: a file with more than 500,000 markers is refused even if its table lists fewer
  objects. That takes an extraordinary file: a damaged one with many repeated objects, or an intact one with
  old object bodies no table lists any longer, an embedded PDF stored uncompressed, or stray `obj` in uncompressed
  content.
- Markers and the `/N` total are capped apart, not added together. One shared cap would halve the worst case but
  refuse more genuine files.
- Ported from `fix/pdf-bruteforce-cap-on-1530`, written against #1530 before #1668 and #1688 added the capped table
  and the object-stream `/N` count; only the pre-count was still missing on main.

```decision-log
| 2026-12-17 | PDFBox's brute-force repair scan is bounded by a pre-count of the markers it can store | Its marker map sits outside the counting resolver, and an intact file with one dangling reference triggers it after the resolver is gone; a 20 MB file loaded and held 153 MB | Refusing lenient repair above a file size (refuses genuine damaged files, bounds nothing exactly); a regex pre-scan of xref sections (bypassable) |
```
