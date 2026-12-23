## ✨ feat(mcp): document library tools and plugin skill (2026-12-21)

**Repo:** EDDI (`feat/doc-library-mcp`) — work package WP-5b.4 of the PDF-documents plan.

### What changed and why

The document library (personal, WP-5a.5; team, WP-5b.1/5b.2) was reachable from a conversation and over REST, but not from an MCP client such as Claude Code. Five MCP tools close that gap without a second authorization path.

- **`McpDocumentLibraryTools`** — `list_library_documents`, `read_library_document`, `search_library_document`, `add_library_document`, `delete_library_document`. Every tool calls the in-process `RestDocumentLibrary`, so whose library it is, the team access levels (`LibraryAccessCheck`), withheld files (I3b), quotas, the uniform `NOT_FOUND` and the team audit records are decided by the code REST runs. A refusal keeps its REST status as `errorCode` (`AGENT_ORIGINATED` keeps its own code; the resource throws a plain `WebApplicationException`, which `toolFailure` would have reported as `INTERNAL`).
- **Identity from the token.** MCP runs outside a conversation: the caller is the request's principal and team subjects, as over REST. No tool takes a user id or an owner; a test pins the argument names.
- **Audit surface.** `RestDocumentLibrary.listDocuments`, `addDocument` and `removeDocument` gained overloads that take the `DocumentLibraryAudit.Surface`; the REST methods pass `REST`, the tools `MCP`, so a team record says which door was used. Add, delete and search are also `@McpAudited` (targets: conversation and team — never the file's ref or the search words).
- **Team add over MCP** is the user acting directly, so it asks for no approval, but needs verified membership (an administrator outside the team gets `NOT_FOUND`, as over REST). A team add or removal made by an agent's own tool call is refused with `AGENT_ORIGINATED` by the resource itself, for REST and MCP alike: an agent's call is not the user's confirmation. The admin-action record of such a refusal now has the status REST answers, `403`; it was `400` for every MCP tool that answers this code, the HITL decision tools included (`McpAuditInterceptor.statusOf`).
- **Roles.** New tier `McpRoles.LIBRARY` = `eddi-admin`, `eddi-editor`, `eddi-user`, the `@RolesAllowed` of `IRestDocumentLibrary` (`eddi-viewer` absent, as over REST); `McpRoleTierParityTest` mirrors it against the REST interface.
- **Filter.** `McpToolFilter` hides the five tools where no library can exist for an MCP caller — no attachment store, or authorization off without `eddi.documents.library.allow-self-asserted=true` — since every call would answer `NOT_FOUND` there.
- **Skill.** `integrations/claude-plugin/skills/eddi/SKILL.md` gains "Your document library" (sharing with a team is the user's explicit decision; search does not look inside documents; `NOT_FOUND` does not say why). `storageRef` is now a real tool argument, so it left `SkillToolReferencesTest.NOT_ARGUMENTS`.
- **Docs.** [MCP Server → Document Library Tools](../mcp-server.md#document-library-tools-5), the role matrix, Tool Filtering, the audited-tools list; [Document Handover](../document-handover.md#the-library-over-rest) (over MCP); tool count 149 in `docs/mcp-server.md`, `docs/mcp-client.md`, `docs/README.md` and `README.md`. Counted from the sources, two older numbers on the MCP Server page were too low and are corrected: the arguments (199 of 500 required) and the channel-integration tools (16).

### Design decisions

- **`search_library_document` searches titles, names and file names, lexically.** The lexical text search that exists, `searchDocument`, works inside a conversation: it reads a file's stored text through that conversation's grant. A conversation-less text reader would be a second authorization path, so the tool is the REST `query` match (audited as `searched`, without its words) and says so in its description and its result (`"search": "lexical"`). Searching document text over MCP waits for the semantic index (6.2).
- **`read_library_document` returns the details, not the bytes** — the REST `readLibraryDocument`. Downloading stays on REST (`…/{ref}/content`, with its safe headers); restoring stays on REST.
- **`list_library_documents` takes no query**, so a listing is never a search record; `search_library_document` requires one.
- **Search is also an admin-action entry over MCP.** REST records the add and remove (POST/DELETE, `AdminActionAuditFilter`) but not a search (GET); the MCP search is `@McpAudited` as well, so MCP records slightly more than REST.
- **The documented count is 149, the listed count can be 144**: with authorization off and no self-asserted opt-in (the default local setup) the filter leaves the five tools out of `tools/list`.
- **The authorization matrix gains the MCP path** (`DocumentLibraryAuthorizationMatrixTest`): the personal REST rows for list, read, search, add and remove, and the team rows for the same actions, through the tools.
- **No new property** for "library disabled": there is no deployment-wide personal-library switch, so the filter derives availability from the conditions under which REST answers everyone 404.

### Not verified

- An end-to-end call over `/mcp` with a Keycloak token carrying a `groups` claim: the unit tests use the real `RestDocumentLibrary` and team gate over mocked security beans. `SpaceContext` reads the groups from the injected `SecurityIdentity`, which the MCP server's request context carries, but no IT exercises it.

### Open questions

- Whether search by title, name and file name only is enough until the semantic index.
- Whether the Platform Operator should learn the five tools: they are MCP-only (the operator calls REST), so no revision note was added.
