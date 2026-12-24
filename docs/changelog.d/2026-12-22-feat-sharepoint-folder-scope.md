## A SharePoint source can read only some folders of a library (2026-12-22)

**Repo:** EDDI (`feat/onedrive-per-user-and-folder-scope`)

**What changed:** `microsoft365Files` gains `folders`, `excludeFolders` and `includeSubfolders`, in the
shape Google Drive sources have. A source without them reads its library through Graph's `delta`
exactly as before. Details: [`docs/rag.md`](../rag.md#reading-only-some-folders-of-a-library).

- `Microsoft365FolderScope` resolves the folders to ids once and records them;
  `Microsoft365FilesSourceConnector` lists them folder by folder and stamps each chunk with its folder chain.
- `FolderScopeRetrievalFilter` applies the scope at retrieval for SharePoint sources too.
- The first time a library read whole is given a folder scope, the next complete run removes what left
  the scope at once, not after the deletion grace. The stored delta cursor is dropped in that run.

**Limits:** a scoped source lists its folders on every run. Chunks ingested before the first scope carry
no folder, so retrieval cannot hide them until that run completes. Tested against an in-memory library
only, not against a live tenant.

```decision-log
| 2026-12-22 | SharePoint folder scope lists the folders on every run instead of keeping a folder index beside `delta` | `delta` covers only a library's root, reports no paths, does not return the files below a renamed folder, and does not say whether it returns those of a moved one. An index would have to repair that in both databases; a listing needs no state and finds every move by absence. The cost is one request per folder per run |
```
