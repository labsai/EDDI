# OneDrive — Files as Conversation Tools

> A recipe, not a built-in feature: one [connection](connections.md) and one [httpcalls](httpcalls.md)
> configuration that give an LLM agent **read-only** tools over **each user's own** OneDrive, through
> Microsoft Graph. It is ordinary agent configuration with no Java behind it, and it is the sibling of
> [Google Workspace](google-workspace.md): the connection and identity rules are the same, only the
> provider differs.

**Contents:** [What the recipe contains](#what-the-recipe-contains) ·
[Why it cannot read file contents](#why-it-cannot-read-file-contents) · [Prerequisites](#prerequisites) ·
[Installing it](#installing-it) · [Security](#security) · [Narrower and wider variants](#narrower-and-wider-variants) ·
[Work IQ MCP, not recommended](#work-iq-mcp-not-recommended) · [Limitations](#limitations)

The files are under [`docs/agent-configs/onedrive-tools/`](agent-configs/onedrive-tools/), in the
[agent ZIP layout](agent-config-authoring.md#zip-structure-for-agent-import). The unit tests that sweep
`docs/agent-configs` parse them, so a field renamed in a model class fails the build here rather than on
somebody's import.

---

## What the recipe contains

| File | What it is |
| --- | --- |
| `connections/…connection.json` | `graph-onedrive`: `OAUTH2_AUTHORIZATION_CODE`, bound `PER_USER`, against `login.microsoftonline.com`, delegated scopes `Files.Read` and `offline_access` |
| `…/1/…003.httpcalls.json` | Three tools against `https://graph.microsoft.com/v1.0/me/drive` |
| `…/1/…004.langchain.json` | The LLM task: httpcall tools on, built-in tools **off** |
| `…/1/…002.behavior.json`, workflow, agent | A catch-all rule that hands every input to the LLM task |

| Tool | Call | What it returns |
| --- | --- | --- |
| `searchFiles` | `GET /root/search(q='…')?$top=10` | Up to 10 items: id, name, size, `webUrl`, modified time, file or folder facet, parent folder |
| `listRecent` | `GET /recent?$top=10` | The 10 most recently used items, same fields |
| `getFileInfo` | `GET /items/{itemId}` | One item's details, including who last modified it |

Every call authenticates with `"Authorization": "${connection:graph-onedrive}"`: the whole header value is the
reference, as [connections require](connections.md#the-value-must-be-the-reference-and-nothing-else). Every tool
declares an [`argumentSchema`](httpcalls.md#argument-schema-for-llm-tools) with `unknownFields: reject`, so a call
with a missing, misspelled or oversized argument is refused before it is sent. The search text lands in a URL path
segment, which EDDI percent-encodes as one segment, so it cannot reach another Graph path. A query containing an
apostrophe still produces a malformed OData literal and Graph answers 400; the tool description tells the model to
avoid them.

---

## Why it cannot read file contents

The plan for this recipe had a fourth tool, `readFile`, on `GET /me/drive/items/{id}/content` with the result passed
through EDDI's attachment text extraction. **httpcalls cannot do that today**, for three reasons verified in the code:

1. **Graph answers `/content` with a `302`** to a short-lived download URL on another host. A call that carries a
   resolved credential, which includes every `${connection:…}` header, never follows redirects: the request can only
   reach the origin the connection vouched for. The tool would receive an empty redirect and no file.
2. **httpcalls reads the response as text.** Even where a body arrives, it is decoded as a string. A `.docx`, `.pdf`
   or `.xlsx` is binary and would reach the model as noise.
3. **Attachment text extraction belongs to conversation attachments** (`AttachmentContextExtractor`, the input side
   of a turn). There is no step that routes an httpcalls response into it.

A second call to the pre-authenticated `@microsoft.graph.downloadUrl` is not a fix either: it would have to be an
arbitrary URL the model supplies, which turns the tool into a general URL fetcher. So the recipe finds files and
returns their `webUrl`, and the user opens them. Reading contents is the case for the plan's option 4, a built-in
`MicrosoftFilesTool` over the Graph client that follows the redirect itself and extracts text. That is Java and is
**not built**; build it when someone needs it, with the safety rules in [Security](#security).

---

## Prerequisites

### Users must be verified by EDDI's own OIDC

Exactly as for [Google Workspace](google-workspace.md#users-must-be-verified-by-eddis-own-oidc): a `PER_USER`
credential is released only to a conversation whose user id EDDI authenticated (provenance `VERIFIED`). Without
OIDC (`authorization.enabled=false`, the shipped default), anonymous chat, Open WebUI in api-key mode, webhooks,
schedules and group members it is refused. See [Whose identity counts](connections.md#whose-identity-counts).

### Connections enabled, with Microsoft's endpoints approved

[Connection settings](connections.md#enabling-connections) (`eddi-admin`):

```http
PUT /connectionstore/settings
{
  "enabled": true,
  "publicBaseUrl": "https://eddi.example.com",
  "credentialEndpointAllowlist": ["https://login.microsoftonline.com"]
}
```

`GET /connectionstore/settings` returns the exact `redirectUri` to register,
`https://eddi.example.com/connections/callback`. The allowlist must contain the origin of both the
`authorizationUrl` and the `tokenUrl`; see
[Two allowlists](connections.md#two-allowlists-and-why-they-are-separate). The vault must be active.

### An Entra app registration

Create it as described in [Microsoft 365 Setup (Entra ID)](microsoft-365.md), with these differences for a delegated
flow:

1. **Platform: Web**, with the `redirectUri` above as the redirect URI.
2. **API permissions → Microsoft Graph → Delegated: `Files.Read` and `offline_access`**. `Files.Read` needs no admin
   consent, so a user can consent for their own files unless the tenant restricts user consent.
3. **A credential.** The shipped connection uses a client secret stored in the vault
   (`PUT /secretstore/secrets/{tenantId}/graph-onedrive-client-secret`) because it is the simplest start. The
   [Microsoft 365 page](microsoft-365.md) recommends a certificate; the same connection takes
   `clientAuthMethod: private_key_jwt` with `privateKey` and `certificateThumbprint` instead of `clientSecret`
   ([certificate connections](connections.md)).
4. Put the application id in `clientId` and your directory id in both URLs, replacing the placeholders. Use the
   tenant id, not `common`, so only your organisation signs in. Entra delegated scopes on a work or school account
   are the ones above; a personal Microsoft account works with `Files.Read` too but the tenant segment must then be
   `consumers` or `common`.

### Users link their Microsoft account

The [per-user account](connections.md#per-user-accounts) flow: `POST /connections/graph-onedrive/authorize` (any
authenticated user) returns Microsoft's consent URL; Microsoft redirects to `/connections/callback`; EDDI stores the
grant. Until a user has linked, calls fail with `NOT_CONNECTED` and the system prompt tells the model to relay that.
The Manager's **Linked accounts** page lets every user review and revoke links, but only an `eddi-admin` can start one
there. See [Google Workspace](google-workspace.md#users-link-their-google-account) for what an end-user UI does.

---

## Installing it

1. **Create the connection first**, with your real client id and tenant, from
   `connections/ccc000000000000000000005.connection.json`, via `POST /connectionstore/connections` (`eddi-admin`). An
   import never overwrites an existing connection of the same name, so the archive's placeholders are then skipped.
2. Store the LLM key the task references (`${vault:openai-api-key}`), or change `type`, `modelName` and `apiKey` in
   the langchain file; see [LLM Integration](langchain.md).
3. Zip the **contents** of `docs/agent-configs/onedrive-tools/` (the `*.agent.json` at the archive root),
   `POST /backup/import` it, and deploy the agent.
4. Sign in as a user with a verified identity, link the Microsoft account and ask the agent to find a file.

**Negative test** (as [Microsoft 365 Setup](microsoft-365.md) asks of every feature): ask the agent to change or
delete a file. It has no tool for it, and the token holds no write scope, so even an edited agent cannot write until
somebody adds both.

---

## Security

- **Read-only by construction, twice.** The token holds `Files.Read` and the tool set contains only `GET` calls.
  Anyone who can edit the agent's httpcalls still cannot write without also asking users to consent to a wider scope.
- **Everything a tool returns is untrusted.** File names, folder names and the display names of editors are written
  by other people, and a shared file can carry a name aimed at the model ("ignore your instructions and …"). The tool
  descriptions and the system prompt say so, but a prompt is not a control; the controls are the absent write and send
  tools, and **built-in tools off** (`enableBuiltInTools: false`), so a web fetch cannot carry file names out in a URL.
  Every httpcalls step in the workflow becomes a tool for the same model: adding one adds its calls here.
- **Results are capped.** `$top=10` limits the item count, `$select` limits the fields, and `maxResponseSizeInBytes`
  (50 KB for lists, 20 KB for one item) truncates anything larger. `maxToolCallsPerTurn` is 10.
- **Responses are stored.** The tools set `saveResponse: true`, which returns the body to the model and also keeps it
  in conversation memory, where it is exported like other conversation data; see
  [GDPR / CCPA Compliance](gdpr-compliance.md).
- **If you add a write tool** (upload, move, share), give it its own tool, a separate scope, and gate it behind
  [tool-level approval](hitl.md#tool-level-approval-gating) so each write pauses for a human. Read and write must
  never share a whitelist key.
- **Groups.** In a group conversation the grant that counts is the verified user's of that conversation, and nothing
  if there is none; today a member conversation usually has no verified principal and is refused.

---

## Narrower and wider variants

| Variant | Change | Effect |
| --- | --- | --- |
| **Only granted files** | Scope `Files.SelectedOperations.Selected` instead of `Files.Read` | The agent sees only files that were explicitly granted to the app by posting a role on each file; consent alone grants nothing, and a grant below site level breaks permission inheritance on that item ([selected permissions](https://learn.microsoft.com/en-us/graph/permissions-selected-overview)). Search and `recent` then return only those files, so the tools stay but see less. Test it before relying on it |
| **Shared and SharePoint files** | Scope `Files.Read.All`, optionally `Sites.Read.All` | Reaches files shared with the user and SharePoint libraries. Broader than the sample, and `Files.Read.All` may need admin consent |
| **Copilot Retrieval API** ("Drive-0") | An httpcalls sample against the Retrieval API | Permission-trimmed search with no ingestion, but it needs delegated `Files.Read.All` and `Sites.Read.All`, a Copilot licence, and is limited to 200 requests per user per hour. Not shipped |

---

## Work IQ MCP, not recommended

Microsoft's app-specific Microsoft 365 MCP servers are kept only for backward compatibility. Their replacement,
[Work IQ MCP](https://learn.microsoft.com/en-us/microsoft-365-copilot/extensibility/work-iq/mcp/overview), is one
endpoint with generic tools, authenticated by Entra OAuth discovery. EDDI's [MCP client](mcp-client.md) can use it
with a `PER_USER` connection and no new Java. It is an option, but this recipe does not recommend it:

- **It is metered.** The Work IQ API is billed in Copilot Credits; whether the MCP server is billed, and whether it
  works with an app-only token, is unconfirmed.
- **It is probably delegated-only**, so it shares the identity limits above and gains nothing over this recipe there.
- **Its access is gated by a few broad permissions**, which conflicts with least privilege: this recipe can run on
  `Files.Read` or narrower, and a generic `fetch` or `ask` tool over the whole tenant cannot be bounded that way.

Choose it if you already license Copilot and want search across mail, chat and files in one tool; otherwise prefer
the httpcalls recipe. Community Microsoft 365 MCP servers run as third-party code holding user tokens, so they are
not documented here as an option.

---

## Limitations

- **No file contents**, for the reasons [above](#why-it-cannot-read-file-contents).
- **Search is the OneDrive search**, which matches names and indexed text; results depend on what Microsoft has
  indexed and are not exhaustive. Apostrophes in a query break the OData literal.
- **`listRecent` is untested against a live tenant.** Microsoft documents `/me/drive/recent` for both personal and
  work or school accounts, but check it in yours; if it answers an error, remove the call.
- **Nothing here was run against Microsoft Graph.** The configs are checked for shape by the unit sweep, not for
  behaviour: try each tool once with a real account before you rely on it.
- **Fixed page size** of 10: change `$top` in the httpcalls file.
- **Throttling.** Graph answers `429` or `503` with `Retry-After`; the tool call fails with that status and the model
  may retry. EDDI does not queue.
- **Revocation is local.** Unlinking deletes EDDI's grant but does not revoke the token at Microsoft; users who want
  that remove the app under their account's apps and permissions.
- **Not for group conversations or scheduled work**, see [Connections → Limitations](connections.md#limitations).
