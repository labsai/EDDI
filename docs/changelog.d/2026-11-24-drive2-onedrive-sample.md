## 📄 docs(agent-configs): OneDrive tools sample, Drive-2 (2026-11-24)

**Repo:** EDDI · **Branch:** `docs/drive2-onedrive-sample` (cut from `feat/teams-integration`, which holds `docs/microsoft-365.md`)

Plan item 9 of the Discord / Teams / Microsoft 365 umbrella plan (§11.2 option 1): OneDrive as read-only agent tools, as a worked config and a docs page. No Java.

### What changed and why

- **`docs/agent-configs/onedrive-tools/`**: a `PER_USER` `OAUTH2_AUTHORIZATION_CODE` connection `graph-onedrive` (delegated `Files.Read` + `offline_access`, `baseUrlAllowlist` Graph only) and one httpcalls config with `searchFiles` (`/root/search(q=…)`) and `getFileInfo`, each with an `argumentSchema`, `$top`/`$select`, a response size cap and descriptions that frame results as untrusted. Built-in tools off. Same layout as `google-workspace-tools`, so both sweep tests cover it.
- **[`docs/onedrive-tools.md`](../onedrive-tools.md)**: setup against the Entra page, security, the narrower `Files.SelectedOperations.Selected` variant, the wider and Copilot Retrieval variants, and Work IQ MCP documented as an option that is not recommended (metered in Copilot Credits, delegated-only, three admin-consent scopes, write tools).
- Links from `SUMMARY.md`, `microsoft-365.md`, `connections.md` and `agent-config-authoring.md`.

### Design decisions

- **No `readFile` tool.** The first idea was `/items/{id}/content` through attachment text extraction. Checked in `ApiCallExecutor`: a call with a resolved credential header (every `${connection:…}`) never follows redirects, Graph answers `/content` with a 302, httpcalls decodes bodies as text, and nothing routes a response into the attachment extraction pipeline (`AttachmentForwarder`, `modules/ingestion/extract`). A second call to the download URL would be an arbitrary-URL fetcher. `getFileInfo` returns `webUrl` instead; reading contents needs a Graph-client-based tool, not built here (`feat/sharepoint-s1` adds the client and extractors).
- **Not run against live Graph**, which is stated on the docs page.

### Next

Option 4 only if someone needs file contents. Operator prompt untouched: no endpoint, field or default changed.

### Review against current Microsoft docs (2026-12-07)

- **`listRecent` removed.** [drive: recent](https://learn.microsoft.com/en-us/graph/api/drive-recent?view=graph-rest-1.0) (updated 2026-03-21) says the API "stops returning data" after November 2026 and names no replacement.
- **Entra portal steps updated** from the register-app, add-redirect-URI and add-credentials pages (all updated 2026-12-05): the redirect URI is added under Authentication → Redirect URI configuration → Add Redirect URI (the old "Add a platform" wording is gone), the supported-account-type labels, the client-secret caps (24 months, under 12 recommended, certificates preferred).
- **Work IQ MCP facts corrected** from the overview, permissions, enable and tool-reference pages (2026-06 to 2026-11): delegated-only, three admin-consent scopes, usage-based billing as a prerequisite, write tools blocked by default by tenant policy. The earlier "probably delegated-only" and "a few broad permissions" are now stated from the pages.
- **Selected permissions** per [permissions-selected-overview](https://learn.microsoft.com/en-us/graph/permissions-selected-overview) (2026-02-26): roles, inheritance break, delegated form. Whether drive search works under `Files.SelectedOperations.Selected` is not stated there and is marked untested.
