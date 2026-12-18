## SharePoint S1: connection USE check and library scope (2026-12-18)

**Repo:** EDDI · **Branch:** `feat/sharepoint-s1`

Found by the pre-push review of the merges. Both gaps came from main's Drive-only checks, which arrived
in the merge with no SharePoint branch.

- **Naming a SharePoint connection needs USE on it.** `SourceConnectionAccess.connectionOf`, added on
  main for Drive (#1495), read only `googleDrive.connection`, and any other type passed unchecked. An
  editor with EDIT on a knowledge base but no USE on a `SERVICE` connection could therefore save,
  import, run, preview or re-embed a `microsoft365Files` source that names it. A run would then copy the
  whole library into a knowledge base whose readers the connection's owner never approved.
  - Fix: `connectionOf` now returns the connection of the source's own type, and the field that names
    it, so the refusal names `microsoft365Files.connection`. A leftover block on a source switched to
    another type is still ignored.
  - Every caller of the check is covered, because they all go through `SourceConnectionAccess`: the
    store, the run and preview REST, import, upgrade, re-embed and the cursor reset.
- **A changed SharePoint library is a changed scope.** `IngestionSource.sameScopeAs` returned true for
  every type except Drive, so two gaps followed:
  - A save that pointed a SharePoint source at another site, library, drive id or connection did not
    withdraw what the run in flight wrote.
  - A schedule that survived a failed sync was not treated as stale, and it would keep listing the old
    library.

  Fix: `Microsoft365FilesSource.readsSameLibraryAs` compares connection, site, drive id and library
  name. The library name is matched ignoring case, as the connector looks it up; blank is the same as
  absent, and `Documents` is the default.
- **The stale-schedule size check covers SharePoint.** It read `googleDrive.maxFileBytes` only. A stale
  SharePoint schedule with a smaller cap is worse than a Drive one: the connector sends an explicit
  delete for a known file over its cap, so the old schedule would remove what the newer cap indexed.
  The check now uses `IngestionSource.maxFileBytesOrNull()`, which reads the block of the source's own
  type.

**Docs.** `docs/rag.md`: the "Who may name a connection" paragraph and the SharePoint `connection` row
now say that the rule covers SharePoint.

**Tests.**
- New in `SourceConnectionAccessTest`: `sharePointConnectionIsChecked` and
  `leftoverSharePointBlockOnAnotherTypeIsIgnored`. The Drive refusal test now also checks that the field
  is named.
- New in `RagSourceScopeChangeCleanupTest`: `sharePointScopeFields` and `maxFileBytesOfTheOwnType`.
- New in `RagSourceIngestionServiceTest`: `aStaleSharePointScheduleStopsTheFire`.
- Mutation check: control green, 7 of 7 mutants killed. They covered the SharePoint branch removed, the
  type check removed, the scope always reported as the same, a case-sensitive library name, the drive
  id ignored (killed once a case was added where only the drive id differs), and the SharePoint size cap
  read as null.

**Second review round.** The site is now compared the way the connector addresses it
(`Microsoft365FilesSource.siteKey`): the host and the non-empty path segments, ignoring case.
Previously `contoso.sharepoint.com:/sites/HR` and `Contoso.sharepoint.com:/sites/hr/` counted as a
scope change, so an edit during a run withdrew everything the run wrote and the whole source had to be
embedded again. Mutation check: 2 of 2 killed (normalisation removed, case kept).
