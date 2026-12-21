## ✨ feat(mcp): document library tools and plugin skill (2026-12-21)

**Repo:** EDDI (`feat/doc-library-mcp`, stacked on `feat/doc-team-add` / WP-5b.2, which is stacked on PR #1709) — work package WP-5b.4 of the PDF-documents plan.

### What changed and why

The document library (personal, WP-5a.5; team, WP-5b.1/5b.2) was reachable from a conversation and over REST, but not from an MCP client such as Claude Code. Five MCP tools close that gap without a second authorization path.

- **`McpDocumentLibraryTools`** — `list_library_documents`, `read_library_document`, `search_library_document`, `add_library_document`, `delete_library_document`. Every tool calls the in-process `RestDocumentLibrary`, so whose library it is, the team access levels (`LibraryAccessCheck`), withheld files (I3b), quotas, the uniform `NOT_FOUND` and the team audit records are decided by the code REST runs. A refusal keeps its REST status as `errorCode` (the resource throws a plain `WebApplicationException`, which `toolFailure` would have reported as `INTERNAL`).
- **Identity from the token.** MCP runs outside a conversation: the caller is the request's principal and team subjects, as over REST. No tool takes a user id or an owner; a test pins the argument names.
- **Audit surface.** `RestDocumentLibrary.listDocuments`, `addDocument` and `removeDocument` gained overloads that take the `DocumentLibraryAudit.Surface`; the REST methods pass `REST`, the tools `MCP`, so a team record says which door was used. Add, delete and search are also `@McpAudited` (targets: conversation and team — never the file's ref or the search words).
- **Team add over MCP** is the user acting directly, so it asks for no approval, but needs verified membership (an administrator outside the team gets `NOT_FOUND`, as over REST). A team add made by an agent's own tool call (the `AgentCallMarker` header, read through `AgentOriginatedRequests`) is refused with `AGENT_ORIGINATED`: an agent's call is not the user's confirmation, and without this check an agent holding the user's token could skip the mandatory approval of `addToTeamLibrary`.
- **Roles.** New tier `McpRoles.LIBRARY` = `eddi-admin`, `eddi-editor`, `eddi-user`, the `@RolesAllowed` of `IRestDocumentLibrary` (`eddi-viewer` absent, as over REST); `McpRoleTierParityTest` mirrors it against the REST interface.
- **Filter.** `McpToolFilter` hides the five tools where no library can exist for an MCP caller — no attachment store, or authorization off without `eddi.documents.library.allow-self-asserted=true` — since every call would answer `NOT_FOUND` there.
- **Skill.** `integrations/claude-plugin/skills/eddi/SKILL.md` gains "Your document library" (sharing with a team is the user's explicit decision; search does not look inside documents; `NOT_FOUND` does not say why). `storageRef` is now a real tool argument, so it left `SkillToolReferencesTest.NOT_ARGUMENTS`.
- **Docs.** [MCP Server → Document Library Tools](../mcp-server.md#document-library-tools-5), the role matrix, Tool Filtering, the audited-tools list; [Document Handover](../document-handover.md#the-library-over-rest) (over MCP); tool count 136 → 141 in `docs/mcp-server.md`, `docs/mcp-client.md`, `docs/README.md` and `README.md`.

### Design decisions

- **`search_library_document` searches titles, names and file names, lexically.** The plan's "lexical until 6.2" assumed WP-4.4b's lexical `searchDocument`, which is not on this base, and the only stored-text reader (`DocumentParts.text`) is keyed by a conversation's grant. A conversation-less text reader would have been a second authorization path, so the tool is the REST `query` match (audited as `searched`, without its words) and says so in its description and its result (`"search": "lexical"`). Searching document text over MCP waits for 4.4b/6.2.
- **`read_library_document` returns the details, not the bytes** — the REST `readLibraryDocument`. Downloading stays on REST (`…/{ref}/content`, with its safe headers); restoring stays in the Manager and on REST.
- **`list_library_documents` takes no query**, so a listing is never a search record; `search_library_document` requires one.
- **Search is also an admin-action entry over MCP.** REST records the add and remove (POST/DELETE, `AdminActionAuditFilter`) but not a search (GET); the MCP search is `@McpAudited` as well, so MCP records slightly more than REST.
- **The documented count is 141, the listed count can be 136**: with authorization off and no self-asserted opt-in (the default local setup) the filter leaves the five tools out of `tools/list`.
- **The authorization matrix gains the MCP path** (`DocumentLibraryAuthorizationMatrixTest`): the personal REST rows for list, read, search, add and remove, and the team rows for the same actions, through the tools.
- **No new property** for "library disabled": there is no deployment-wide personal-library switch, so the filter derives availability from the conditions under which REST answers everyone 404.

### Not verified

- An end-to-end call over `/mcp` with a Keycloak token carrying a `groups` claim: the unit tests use the real `RestDocumentLibrary` and team gate over mocked security beans. `SpaceContext` reads the groups from the injected `SecurityIdentity`, which the MCP server's request context carries, but no IT exercises it.

### Open questions

- `POST /documentlibrary/documents` with `team` does not refuse agent-originated requests (an agent `httpcall` with a released `${caller:token}`). The MCP tool does; REST should probably get the same check (`AgentOriginatedRequestFilter` or in `RestDocumentLibrary.addDocument`).
- Whether the Platform Operator should learn the five tools: they are MCP-only (the operator calls REST), so no revision note was added.
