## readDocumentUnit names pages a job could not read (2026-12-19)

Repo: EDDI, branch `feat/doc-card-forwarding`.

- `readDocumentUnit` on a large document no longer reports pages of a window the background job could not read as "no extractable text". The result says which pages were not read, and still shows the text of the windows that were.
- `DocumentParts.unreadWindows` lists the unread windows of a page range from the stored scan parts.
