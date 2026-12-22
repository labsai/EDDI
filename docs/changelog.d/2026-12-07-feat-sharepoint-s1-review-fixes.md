## SharePoint S1: current Microsoft docs and fixes from an independent review (2026-12-07)

**Repo:** EDDI · **Branch:** `feat/sharepoint-s1`

The SharePoint source and the shared Graph client were checked against Microsoft's current
documentation (read 2026-12-07 to 2026-12-17), and an independent review of the branch's diff was
answered finding by finding. Each behavioural fix has a test that fails with the fix reverted.

**Checked against Microsoft's docs**

- **Pre-authenticated download URLs retire on 2027-04-01**, not earlier. Sources:
  [devblogs post of 2026-10-08](https://devblogs.microsoft.com/microsoft365dev/pre-authenticated-tempauth-urls-are-retiring-move-to-microsoft-entra-id-tokens-before-april-1-2027/)
  and [`Set-SPOTenantPreAuthSettings`](https://learn.microsoft.com/en-us/powershell/module/microsoft.online.sharepoint.powershell/set-spotenantpreauthsettings)
  (updated 2026-10-19). After the date `/content` answers 200 with the file and a `downloadUrl` wants an
  Entra token. A tenant can opt an app in early with `-UseGraphUrlIsEnabled $true -UseGraphUrlAppsList`.
  EDDI already accepted a direct 200; it now gives that 200 the download deadline too, and a download
  host that asks for a credential fails with a message that names the retirement. The token is never
  sent to that host.
- **Expired delta links.** [`driveItem: delta`](https://learn.microsoft.com/en-us/graph/api/driveitem-delta?view=graph-rest-1.0)
  answers `410 Gone` with `resyncChangesApplyDifferences` or `resyncChangesUploadDifferences`; both
  now count as an invalid cursor (`GraphClient.isResyncCode`).
- **Version fields.** The delta reference says `cTag` is omitted on OneDrive for Business and
  SharePoint; the [scan guidance](https://learn.microsoft.com/en-us/onedrive/developer/rest-api/concepts/scan-guidance)
  says to compare it. [`hashes`](https://learn.microsoft.com/en-us/graph/api/resources/hashes?view=graph-rest-1.0)
  guarantees `quickXorHash` on business drives. The version is now `quickXorHash`, else `cTag`, else
  `eTag` (`Microsoft365FilesSourceConnector.versionOf`); before, a library whose delta omits `cTag`
  re-downloaded every file on every run.
- **Selected scopes.** [Site grants](https://learn.microsoft.com/en-us/graph/api/site-post-permissions?view=graph-rest-1.0)
  take `grantedToIdentities` and the granting caller needs `Sites.FullControl.All`;
  [list grants](https://learn.microsoft.com/en-us/graph/api/list-post-permissions?view=graph-rest-1.0)
  take `grantedToV2`, and the [overview](https://learn.microsoft.com/en-us/graph/permissions-selected-overview)
  and the list reference disagree on that caller's permission. The delta and `/content` permission
  tables list no Selected scope, so that stays on the live-tenant list. `docs/rag.md` says all of this.
- **Throttling.** [SharePoint's throttling guidance](https://learn.microsoft.com/en-us/sharepoint/dev/general-development/how-to-avoid-getting-throttled-or-blocked-in-sharepoint-online)
  asks to pause every request after a 429/503 and to send a decorated `User-Agent`; both already held.
  A throttled download now stops the whole run (Phase F's `throttledFetch`).
- **ACS / SharePoint Add-ins** retired 2026-04-02
  ([announcement](https://learn.microsoft.com/en-us/sharepoint/dev/sp-add-ins/retirement-announcement-for-azure-acs));
  EDDI uses a Graph-only Entra app and is unaffected.

**What changed**

- `GraphClient`: a timeout is threaded through `send`; the first `/content` leg uses the size-scaled
  download deadline. On the download hop a `404`/`410` is transient (the next run retries it, cursor
  held), a `401`/`403` is a policy failure naming the retirement. A Graph `410` on the first leg of a
  download means the file is gone, not that the cursor expired.
- `Microsoft365FilesSourceConnector`: `maxFiles` is checked after a page, once its next link is
  checkpointed, so a page of files that all count can never stall the run on the same page.
- `IngestionSource`: `web` and `sitemap` are one kind for `sameTypeAs`, so narrowing a website to its
  sitemaps keeps its pages; a blank `driveName` means `Documents`, and the name is trimmed.
- Manager: switching a saved source to a different kind of source asks first and says what is
  removed (new key `ragEditor.sources.switchTypeDescriptionContent`, 11 locales); `web` ↔ `sitemap`
  does not ask. A new SharePoint source starts with `driveName: "Documents"`.
- `docs/rag.md` and `docs/configuration-reference.md`: the points above, the `maxFiles` page
  boundary, absence across runs, and the Graph rows now name the knowledge source as well as mail.

**Refuted, with reasons**

- *A file that grows past `maxFileBytes` is stuck*: the next delta reports it again with a new version,
  and it is tried again; no stall.
- *An unreadable file is downloaded again on each full listing*: yes, by design (no version is
  recorded for a failure), bounded by `maxFiles`, and it never stalls the cursor.
- *A listing spanning several runs never reconciles deletions*: it relies on delta's own deletions
  until a full resync fits one run; documented under "Absence across runs".
- *Add `$select` to delta*: not added; Microsoft's pages disagree on which fields delta returns, and
  `$select` would hide the fallbacks.

**Hotspots for merging:** resolved in the 2026-12-17 merge with Phase F and main (#1495 is on main):
the operator revision became 129, and `sameTypeAs` keeps this branch's `family()` next to main's
`sameScopeAs`.
