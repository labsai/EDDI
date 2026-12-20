## MCP: prompt snippet tools (2026-12-19)

**Repo:** EDDI · **Branch:** `feat/mcp-prompt-snippets`

### What changed

- **Five new MCP tools in `McpPromptSnippetTools`:** `list_prompt_snippets`, `read_prompt_snippet`,
  `create_prompt_snippet`, `update_prompt_snippet` and `delete_prompt_snippet`. Before this, an operator
  setting agents up over MCP could write a system prompt that uses `{snippets.<name>}` but could not
  create the snippet: `create_resource` has no snippet type. The MCP tool count is 141.
- **The tools call REST.** Every call goes to `/snippetstore/snippets` through the loopback client,
  which forwards the MCP caller's credential, as `create_resource` does for the other configuration
  stores. So the role check, the organization binding, the per-snippet access check (`VIEW`, `EDIT`,
  `OWN`), the `[a-z0-9_]+` name rule, the request size limit, the admin-action audit entry, and the
  `PromptSnippetService.invalidateCache()` plus Agent Health marker after each write are REST's own. The
  tools add no second path to the store. The tool gate is `AUTHOR` (`eddi-admin`, `eddi-editor`), the
  `@RolesAllowed` of `IRestPromptSnippetStore`. `McpRoleTierParityTest` now pins that mirror.
- **Dedicated tools, not a `snippet` case in `*_resource`.** The generic resource tools are built for
  workflow extensions (URI cascade, in-use guard, `force`). None of that applies to a snippet, which
  templates reference by name. `PromptSnippet` also ignores unknown properties, so a raw JSON body would
  drop a misspelt field without an error. Typed arguments rule that out. `update_prompt_snippet` changes
  only the fields passed and keeps the rest of the given version.
- **The descriptor is named after the snippet.** The snippet store leaves the descriptor name blank, and
  the Manager sets it with a descriptor patch after it creates a resource. `create_prompt_snippet`, and
  `update_prompt_snippet` when it changes the name or description, send the same patch through
  `/descriptorstore`. Without it a snippet created over MCP would be listed untitled and `filter` would
  never match it. If the patch fails, the snippet is kept and the result carries a `warning`.
- **Loopback refusals keep their reason.** A 400, 404 or 409 from the snippet resource reaches the tool
  as a plain `WebApplicationException`, which `toolFailure` would report as an internal error with a
  reference id. The tools pass the resource's message on with `BAD_REQUEST`, `NOT_FOUND` or `CONFLICT`,
  so a rejected name reports the name rule.
- **Registrations:** `McpToolTiers` (AUTHOR), `McpRoleTierParityTest`, `McpToolContractTest` (count 141),
  `McpToolFilterCoverageTest`, `McpToolSchemaValidationTest` and `McpToolAuditCoverageTest` (the reads
  are read-only; the writes are REST-backed with `@McpAudited(refusalsOnly = true)`).
- **Docs:** [`mcp-server.md`](../mcp-server.md) (new Prompt Snippet Tools section, counts, Role Mapping),
  [`prompt-snippets-guide.md`](../prompt-snippets-guide.md) (Over MCP), the README tool count, and the
  `eddi-admin` skill's config gotchas.

- **Review round:** the docs and the `eddi-admin` skill now say that a snippet created over MCP lands in the
  caller's default workspace (no `X-EDDI-Space` header is sent) and that `list_prompt_snippets` shows a stored
  record, not an agent's effective binding.

### Not changed

- **The Platform Operator.** Its allow-list (`tool-scopes.ts`) holds REST paths, not MCP tools, and has
  no snippet endpoints today. Giving the operator snippet authoring is a separate decision, so the
  allow-list and the operator revision are unchanged.

### Tests

- `McpPromptSnippetToolsTest` runs the tools against the real `RestPromptSnippetStore`, with the store,
  descriptor store, access guard and snippet cache mocked. It covers each tool's success path, the name
  rule, not-found, the access guard refusals, the role gate for `eddi-user`, `eddi-viewer` and
  `eddi-approver`, and cache invalidation after create, update and delete. A stub proxy covers the
  loopback-shaped 400, 404 and 409.
