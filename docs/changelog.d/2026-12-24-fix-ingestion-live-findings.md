## fix(ingestion,connections): images queued under changed media settings are not lost, and a refused service token is replaced (2026-12-24)

**Repo:** EDDI (`fix/ingestion-live-findings`), findings of a live run of `main` on MongoDB and PostgreSQL

### What changed

- **An image queued with media on and drained with media off is indexed once media is on again.** The
  drain settled its queued work as done, so the next listing took the image for handled. It now forgets
  that work and owes the source one full listing. The same holds for an image drained under a lowered
  `maxMediaBytes`, also when only the current version of the knowledge base has the lower one, and for a
  Google Drive file whose size the listing gave, drained under a lowered `googleDrive.maxFileBytes`
  (not a Google Docs, Sheets or Slides export: those have no listed size and are settled as done).
  The listing is owed as well when removing the earlier vectors fails in that drain and the removal is
  queued in the image's place.
- **A drain stopped by the run's deadline says so.** With documents still queued, the run ends with
  `TIME_LIMIT` instead of `COMPLETED`. Coverage, and so removals, are unchanged; the Manager's text for it no
  longer says that nothing was treated as deleted, and it shows a pause instead of a green tick. The
  continuation is scheduled best effort: the text says to run the source again for what does not continue.
- **A service token refused before it expires is replaced.** Google Drive and Microsoft Graph calls
  (files and mail) that get a `401` drop the stored token and try once more; a second call refused at
  the same moment waits until that token is gone. A token less than a minute
  old is kept, so an account the provider refuses does not cost a token request per call. A key that no
  longer works at the token endpoint is tried on every use, as it was once its token had expired. Tokens of
  users and mailboxes are never dropped. Replacing one takes none of the retries meant for throttling.
- **A revoked grant stays revoked.** Its status was checked only before the refresh claim, so a grant
  marked `REVOKED` right after that read could be dropped as a refused token, or renewed and written back
  as active. It is now checked again under the claim, and before a new service token is stored.
- **A refused service account names its credential.** The error said "The user must reconnect".
- **Google Drive's `fileNotExportable` is a property of the file**, like `cannotExportFile`. It was read as a
  credential problem.
- **Docs.** `docs/rag.md` denied the `/search` endpoint it documents further down.

### Design decisions

- The queued row is withdrawn only after the cursors are cleared, and the clearing is bound to the run.
  When it cannot be done, the row stays queued.
- When the removal of such a file's vectors fails, a queued deletion takes the row's place. The cursors are
  cleared before that deletion is queued, so a process that stops in between lists once too often, not never.
- Work queued by an earlier build carries no listed size. Drained under a lowered limit before a new
  listing replaces it, it is still settled as done. No release is affected.
- No API sets `REVOKED`; the checks are for a row edited in the database or by a later writer.
- Images already lost this way by an earlier build from `main` are not found by themselves. No release
  is affected. Change the file, or run the source once with media off and once with it on.
- Other callers with a refused OAuth token (httpcalls, MCP, A2A, IMAP and SMTP logins) do not retry; they fail
  until the token expires.
- Running a knowledge base version that still has images on, while the current one has them off or has a lower
  `maxMediaBytes`, lists the source in full each time, and reads the images over the lower limit again.
