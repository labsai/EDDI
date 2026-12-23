## fix(ingestion): image indexing charges only answered calls and loses no edit or deletion while media is off (2026-12-22)

**Repo:** EDDI (`fix/ingestion-media-followup`), follow-up to labsai/EDDI#1717, closes labsai/EDDI#1760

### What changed

- **Media switched off on a Google Drive source.** The queued removal of an indexed image now
  carries its reason. It is dropped when the source reads images again, and a real deletion of the
  same file replaces it, on MongoDB and PostgreSQL alike; an image that its name or size excludes as
  well is a real deletion. On a vector store that cannot delete, the document's record stays, because
  its entries are still there. Dropping a queued removal makes the next run list the source in
  full, so that switching media off again removes the image even if only a continuation ran between.
- **An edit made while media was off is not lost** when that run fails between two pages of the
  change feed: every page committed under changed filters owes a full listing. An image moved to
  another folder is no longer removed with the folder it left.
- **Cost.** Only media calls the provider answered are charged, including the native vector when the
  caption then fails, and a native call answered with the wrong number of vectors. A caption call
  that was rejected or broke off is not. Native entries are left out of `costPerThousandSegments`.
- **Limits.** On Drive the smaller of `settings.media.maxMediaBytes` and `googleDrive.maxFileBytes`
  caps a download, and changing `maxMediaBytes` lists the source in full. An image whose listed size
  is over either limit is counted as skipped media with its own reason. The size check at upload is
  the one a run applies, and both count a TIFF's strips and tiles.
- **Stale schedules** are also skipped when the newest version switched media on, or changed
  `maxMediaBytes`, the vectors or the companion model. The paid-tier acknowledgement counts exactly
  where the deployment requires it.
- **During a run** the embedding key's grant is checked again right before a caption is embedded, and
  the deadline again after an image is decoded.
- **The operator prompt** points at the media section of `docs/rag.md` again.

### Design decisions

- Two queued deletions are the same work only when their payload is the same. That is what lets a
  real deletion replace a media withdrawal without a second kind of queue entry.
- A schedule that reads media differently is skipped, text documents included, until the knowledge
  base is saved again. Existing checks for scope and `maxFileBytes` do the same.
