## 📄 docs(agent-configs): OneDrive tools sample, Drive-2 (2026-11-24)

**Repo:** EDDI · **Branch:** `docs/drive2-onedrive-sample` (cut from `feat/teams-integration`, which holds `docs/microsoft-365.md`)

Plan item 9 of the Discord / Teams / Microsoft 365 umbrella plan (§11.2 option 1): OneDrive as read-only agent tools, as a worked config and a docs page. No Java.

### What changed and why

- **`docs/agent-configs/onedrive-tools/`**: a `PER_USER` `OAUTH2_AUTHORIZATION_CODE` connection `graph-onedrive` (delegated `Files.Read` + `offline_access`, `baseUrlAllowlist` Graph only) and one httpcalls config with `searchFiles` (`/root/search(q='…')`), `listRecent` and `getFileInfo`, each with an `argumentSchema`, `$top`/`$select`, a response size cap and descriptions that frame results as untrusted. Built-in tools off. Same layout as `google-workspace-tools`, so both sweep tests cover it.
- **[`docs/onedrive-tools.md`](../onedrive-tools.md)**: setup against the Entra page, security, the narrower `Files.SelectedOperations.Selected` variant, the wider and Copilot Retrieval variants, and Work IQ MCP documented as an option that is not recommended (metered, probably delegated-only, broad permissions).
- Links from `SUMMARY.md`, `microsoft-365.md`, `connections.md` and `agent-config-authoring.md`.

### Design decisions

- **No `readFile` tool.** The plan called for `/items/{id}/content` through attachment text extraction. Checked in `ApiCallExecutor`: a call with a resolved credential header (every `${connection:…}`) never follows redirects, Graph answers `/content` with a 302, httpcalls decodes bodies as text, and nothing routes a response into `AttachmentContextExtractor`. A second call to the download URL would be an arbitrary-URL fetcher. `getFileInfo` returns `webUrl` instead; reading contents is the plan's option 4 (a `MicrosoftFilesTool`), not built.
- **Not run against live Graph**, which is stated on the docs page.

### Next

Option 4 only if someone needs file contents. Operator prompt untouched: no endpoint, field or default changed.
