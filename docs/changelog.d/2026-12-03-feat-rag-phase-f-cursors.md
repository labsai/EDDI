## RAG ingestion: stored change cursors, multi-partition runs, full resync (Phase F) (2026-12-03)

**Repo:** EDDI · **Branch:** `feat/rag-phase-f-cursors`

The connector contract from F1 (#1303) carried a cursor and partitions, but the pipeline stored no
cursor and refused more than one partition. This makes both real, so the authenticated sources
(SharePoint S1, Google Drive G1) can resume a change feed instead of listing a whole library every
run.

**What changed**

- `IIngestionStateStore` gains `cursors`, `saveCursor`, `clearCursor` and `clearCursors`, one opaque
  cursor (at most 8 KB) per source and partition. Stored in a new `rag_ingestion_cursors` table on
  PostgreSQL and as an array on the source's `rag_ingestion_sources` row on MongoDB. It is an array,
  never a map, because partition ids contain `.` and `$`. `invalidateContent` and `purgeSource` now clear the
  cursors too. A run whose vector store changed must list every document again, and a resumed change
  feed would re-embed only the changes.
- **Cursor writes are fenced on the run, the first insert included.** PostgreSQL checks the run is the
  source's `RUNNING` one in the same statement. MongoDB cannot join, so `startRun` stamps the source
  row with the owning run and generation, while the reaper and `finishRun` release it. The shared
  `IngestionCursorStoreContract` runs on both backends and on the in-memory double.
- `DiscoveryContext.checkpoint(String)`: a connector checkpoints after each page, so a backfill longer
  than one run resumes. The pipeline stores a checkpoint only while everything handed over for the
  partition is durably settled. After a transient failure, an embedding or removal that did not land,
  an unverified ownership, or a budget deferral, the cursor stays put for the rest of the run, because
  a change feed never reports that document again. A document too large for the whole segment budget
  is a permanent failure and does not hold it.
- **Multi-partition runs.** Each partition is discovered from its own cursor. An unreadable partition
  is logged and skipped, and the run concludes nothing from absence. When every partition fails, the
  run fails as before. Absence is reconciled only when every partition was listed in full in the same
  run, because document rows carry no partition.
- `SourceError.CursorInvalid` clears the partition's cursor and lists it again in the same run, once.
  Cursors of partitions the source no longer lists are dropped.
- `settings.fullResyncEveryDays` (default 7, range 1–365). Once the listing a cursor continues is older,
  the next run ignores every cursor and lists the source in full.
- `POST /ragstore/rags/{id}/sources/{sourceId}/reset-cursor?version=N` (EDIT) forgets the cursors under
  the run claim: 409 while a run is in flight, so its next checkpoint cannot undo the reset.
- Meters `eddi.ingestion.cursor.resets{reason=invalid|resync|partition_removed|operator}` and
  `eddi.ingestion.cursor.held`, with two panels on the Full Metrics Reference dashboard.
- Docs: [`rag.md`](../rag.md#source-connectors-for-contributors) (how the framework treats a cursor),
  the settings and REST tables, and [`metrics.md`](../metrics.md).

**Decisions**

- No partition column on document rows yet. Mixed coverage (one partition full, another incremental)
  therefore trusts no absence anywhere. A per-partition reconciliation is the large-scale plan's work
  table (phase L).
- A backfill that spans runs reports `INCREMENTAL`, not `FULL_LISTING`, so it reconciles by explicit
  deletions only.
- Platform Operator unchanged. The reset is a source write, excluded like `run`, `preview` and the
  purge (`planning/operator-write-scope-plan.md` §5). The new setting and meters are in `docs/rag.md`,
  which the operator reads.

**Not done (rest of the Phase F row)**

The sitemap source (§4), framing retrieved chunks as quoted data (§3.6 (1)), token-based embedding cost
with monthly caps (§3.13), a `THROTTLED` stop reason, and a `sourceType` tag on the existing
ingestion meters. No connector uses cursors yet: `web` and `upload` list in full. SharePoint S1 is
the first user.

```decision-log
| 2026-12-03 | RAG ingestion cursors: one opaque cursor per (source, partition), fenced on the owning run including the first insert; advanced only past durably recorded work; absence trusted only when every partition listed in full in one run | Unfenced or early-advanced cursors skip changes a delta feed never resends | Cursor columns on the document rows; storing a cursor only at run end; a partition column on document rows (left to the large-scale plan, phase L) |
```
