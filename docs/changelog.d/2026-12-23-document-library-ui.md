## ✨ feat(ui): the document library in Workforce and the Manager (2026-12-23)

**Repo:** EDDI (`feat/document-library-ui`) — work package WP-5a.6 of the PDF-documents plan.

### What changed and why

The personal and the team document library had a REST API, agent tools and MCP tools, and no screen.

- **Workforce → Documents** (`/workforce/documents`; sidebar, phone navigation, quick switcher). A person browses and searches their own documents and those of their teams, sees who can see each one, opens the details, downloads, removes, restores, and moves a team document they added to another of their teams.
- **Saving a file to the library.** The API takes only a file of one of the caller's own conversations, so there is no upload button. *Add a document* picks a chat and a file in it; in a chat the same is offered under a sent file and under *Files* in the header.
- **Manager → Team libraries** (`/manage/team-libraries`, administrators and editors). The documents of the caller's teams; an administrator also finds any other team and edits its limits. The form shows the value that applies and the operator's maximum. Untouched fields follow the server; a save reads the settings again and lays only the edited fields over them, so stored fields it does not know go back unchanged.
- **LLM task → Documents (PDF) → Document library.** Controls for all seven `library.*` keys. A key left at the deployment default is not written. For the teams, the default and an explicit list (which may be empty: no team) are two choices; removing the last team leaves an empty list.
- **Platform Operator.** May call `GET /documentlibrary/documents` and `GET /documentlibrary/documents/{ref}`: details, never a document's text. Download, add, remove, restore, move and the team settings are not granted.
- **Docs.** [Document Handover → The library in Workforce and the Manager](../document-handover.md#the-library-in-workforce-and-the-manager), [Workspaces → Team document libraries](../workspaces.md#team-document-libraries).

### Design decisions

- **The team is picked from a list, never typed.** The server accepts any group path from an administrator, so a mistyped one would open an empty library and look right.
- **Every text on a team document names administrators too**, before and after saving, because they can read every team library. Moving one says that chats which already opened it can still read it.
- **Teams are offered only where team libraries are on.** Workspaces can be enforced without them (the default), and `GET /workspaces` does not say which. The app asks for a team's listing; a 404 can also mean that this one team is no longer the caller's, so it asks the next (at most five) before taking libraries as off, and asks again the next time.
- **A field somebody else changed is not overwritten silently.** The save says which one and what is stored now; saving again applies the person's value. The settings API has no revision check, so a write landing between that read and the PUT is still lost.
- **The settings form is for administrators only**, because the server answers everyone else with 404. Editors get the documents.
- **The form says that team retention is not applied yet.** It is stored, but this version has no job that deletes a team's documents. The package that adds the job (WP-5b.3) has to change `teamLibraries.retentionHint`.
- **The workspaces API client moved to `@eddi/app-kit`**, because Workforce now needs the caller's teams. The Manager's module re-exports it.

### Shared code touched

- `@eddi/conversation` keeps the `storageRef` of a sent file on its message. It was dropped there, so *Save to library* never appeared under a sent file.
- *Add a document* reads the caller's chats in pages of 100 and offers the older ones; its filter covers the chats read so far and says so.
- `AccessibleDialog` ignores the `space-y-*` margin of its host, which left a strip of the page uncovered by the backdrop.

### Not possible with the API as it is

- A document view does not say whether the caller may change it. So Remove and Move are offered on every team document with the note that only the person who added it (or an administrator) can use them, and the refusal is explained.
- A personal document cannot be moved to a team.
- Nothing lists every team that has a library.
- Removed documents cannot be listed on their own; the page filters them out of the full listing.

**Files:** [`workforce-documents.tsx`](../../ui/workforce/src/pages/workforce/workforce-documents.tsx), [`team-libraries.tsx`](../../ui/manager/src/pages/team-libraries.tsx), [`llm-library-fields.tsx`](../../ui/manager/src/components/editors/llm-library-fields.tsx), [`document-library.ts`](../../ui/packages/app-kit/src/lib/api/document-library.ts)
