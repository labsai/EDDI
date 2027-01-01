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
| `…/1/…003.httpcalls.json` | Two tools against `https://graph.microsoft.com/v1.0/me/drive` |
| `…/1/…004.langchain.json` | The LLM task: httpcall tools on, built-in tools **off** |
| `…/1/…002.behavior.json`, workflow, agent | A catch-all rule that hands every input to the LLM task |

| Tool | Call | What it returns |
| --- | --- | --- |
| `searchFiles` | `GET /root/search(q='…')?$top=10` | Up to 10 items: id, name, size, `webUrl`, modified time, file or folder facet, parent folder |
| `getFileInfo` | `GET /items/{itemId}` | One item's details, including who last modified it |

Every call authenticates with `"Authorization": "${connection:graph-onedrive}"`: the whole header value is the
reference, as [connections require](connections.md#the-value-must-be-the-reference-and-nothing-else). Every tool
declares an [`argumentSchema`](httpcalls.md#argument-schema-for-llm-tools) with `unknownFields: reject`, so a call
with a missing, misspelled or oversized argument is refused before it is sent. The search text lands in a URL path
segment, which EDDI percent-encodes (`'` becomes `%27`, `)` becomes `%29`, `/` becomes `%2F`), so it stays one path
segment as far as EDDI's URL is concerned. How Graph's OData parser treats an encoded `'` or `)` inside `q='…'` was
not tested: an apostrophe most likely yields a malformed literal and a 400, and a crafted value might close the
literal early. The model controls that text, and `argumentSchema` cannot forbid characters (it ignores `pattern`). The
reach is limited to what the user's own read-only `Files.Read` grant allows, and the tool description tells the model
to avoid quotation marks.

**There is no "recent files" tool, on purpose.** An obvious fourth tool would be `listRecent` on `GET /me/drive/recent`. Microsoft's
[drive: recent](https://learn.microsoft.com/en-us/graph/api/drive-recent?view=graph-rest-1.0) page (checked 2026-12-07,
last updated 2026-03-21) says the API "is deprecated and will operate in a degraded state until November, 2026, after
which it stops returning data", and names no replacement. It is December 2026, so the recipe does not call it.
`searchFiles` with a topical query is the substitute.

---

## Why it cannot read file contents

An obvious next tool would be `readFile`, on `GET /me/drive/items/{id}/content` with the result passed
through EDDI's attachment text extraction. **httpcalls cannot do that today**, for three reasons verified in the code:

1. **Graph answers `/content` with a `302`** to a short-lived download URL on another host. A call that carries a
   resolved credential, which includes every `${connection:…}` header, never follows redirects: the request can only
   reach the origin the connection vouched for. The tool would receive an empty redirect and no file.
2. **httpcalls reads the response as text.** Even where a body arrives, it is decoded as a string. A `.docx`, `.pdf`
   or `.xlsx` is binary and would reach the model as noise.
3. **Text extraction belongs to the attachment and ingestion pipeline** (`AttachmentForwarder` and the extractors
   under `modules/ingestion/extract`). Nothing routes an httpcalls response into it.

A second call to the pre-authenticated `@microsoft.graph.downloadUrl` is not a fix either: it would have to be an
arbitrary URL the model supplies, which turns the tool into a general URL fetcher. So the recipe finds files and
returns their `webUrl`, and the user opens them. Reading contents needs a built-in tool over a Graph client
that follows the redirect itself and extracts text. That tool is **not built**. The pieces are now on `main`
(SharePoint S1, #1716): `GraphClient` (`integrations/microsoft/graph`) has `downloadContent`, which follows the one
redirect Graph answers `/content` with, sends no `Authorization` header on that hop, allows https only, applies the
outbound SSRF policy and caps the body; its `GraphCall` can carry a per-user credential; and the extractors under
`modules/ingestion/extract` turn bytes into text. Today only the SharePoint ingestion source
(`Microsoft365FilesSourceConnector`, service credentials) uses the client, so an LLM tool over a user's own OneDrive
would be a new `@Tool` composing these, not a configuration. Give it the safety rules in [Security](#security).

---

## Prerequisites

### Users must be verified by EDDI's own OIDC

Exactly as for [Google Workspace](google-workspace.md#users-must-be-verified-by-eddis-own-oidc): a `PER_USER`
credential is released only to a conversation whose user id EDDI authenticated (provenance `VERIFIED`). Without
OIDC (`authorization.enabled=false`, the shipped default), anonymous chat, Open WebUI in api-key mode, webhooks,
schedules and group members it is refused. With no OIDC at all, a `PER_USER` connection cannot even be saved: the
write answers 400 naming `authorization.enabled`. See [Whose identity counts](connections.md#whose-identity-counts).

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
flow. The menu paths below follow Microsoft's pages as of 2026-12-07
([register an app](https://learn.microsoft.com/en-us/entra/identity-platform/quickstart-register-app),
[add a redirect URI](https://learn.microsoft.com/en-us/entra/identity-platform/how-to-add-redirect-uri),
[add credentials](https://learn.microsoft.com/en-us/entra/identity-platform/how-to-add-credentials), all updated
2026-12-05); the portal moves labels around, so trust the page over this list if they disagree.

1. **Register the app:** [entra.microsoft.com](https://entra.microsoft.com) → **Entra ID → App registrations → New
   registration**. For **Supported account types** choose *Single tenant only* for a deployment that serves one
   organisation, which Microsoft recommends for most apps.
2. **Redirect URI:** the app → **Manage → Authentication → Redirect URI configuration → Add Redirect URI**, choose the
   **Web** tile, enter the `redirectUri` above and select **Configure**. It must be `https` (only localhost may use
   `http`), and it is case-sensitive and matched exactly
   ([redirect URI rules](https://learn.microsoft.com/en-us/entra/identity-platform/reply-url)).
3. **Permissions:** the app → **API permissions → Add a permission → Microsoft Graph → Delegated permissions**, add
   `Files.Read` and `offline_access` (`User.Read` is already there). Microsoft lists `Files.Read` as the least
   privileged delegated permission for both [search](https://learn.microsoft.com/en-us/graph/api/driveitem-search?view=graph-rest-1.0)
   and item reads. Whether a user may consent to it themselves depends on the tenant's user-consent settings; an admin
   can pre-approve it with **Grant admin consent for \<tenant\>** on the same pane.
4. **A credential:** the app → **Certificates & secrets**. The shipped connection uses a client secret
   (**Client secrets → New client secret**; the value is shown once) stored in the vault
   (`PUT /secretstore/secrets/{tenantId}/graph-onedrive-client-secret`) because it is the simplest start. Microsoft
   says client secrets should not be used in production, caps their lifetime at 24 months and recommends under 12.
   Prefer a certificate (**Certificates → Upload certificate**): the same connection takes
   `clientAuthMethod: private_key_jwt` with `privateKey` and `certificateThumbprint` instead of `clientSecret`
   ([an app that authenticates with a certificate](connections.md#an-app-that-authenticates-with-a-certificate-private_key_jwt)).
5. **Connection:** put the application (client) id in `clientId` and your directory (tenant) id in both URLs,
   replacing the placeholders. Use the tenant id, not `common`, so only your organisation signs in. A personal
   Microsoft account needs the account type *Any Entra ID Tenant + Personal Microsoft accounts* and the `common`
   segment; this recipe is written for work or school accounts and is untested with personal ones.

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
  (50 KB for a search, 20 KB for one item) truncates anything larger. `maxToolCallsPerTurn` is 10.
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
| **Only granted files** | Scope `Files.SelectedOperations.Selected` instead of `Files.Read` | The agent sees only files that were explicitly granted to the app. Consent alone grants nothing: someone must also post a role (`read`, `write`, `owner` or `fullcontrol`) on the file or folder through the `permissions` endpoint, and the grant breaks permission inheritance on that item. All the Selected scopes now come in delegated and application form, and a delegated call is also limited by what the signed-in user can open ([selected permissions](https://learn.microsoft.com/en-us/graph/permissions-selected-overview), updated 2026-02-26). The tools stay but `searchFiles` sees only granted files. Microsoft's page does not say whether drive search works under this scope, so test it before relying on it |
| **Shared and SharePoint files** | Scope `Files.Read.All`, optionally `Sites.Read.All`; change the search path to `/search(q='{query}')`, which Microsoft documents as `/me/drive/search(q='…')` | Microsoft's search page says the drive-level form can include items shared with the current user, marked with a `remoteItem` facet. Broader than the sample; check whether `Files.Read.All` needs admin consent in your tenant. Note that `sharedWithMe` and `recent` are deprecated, so do not build on them |
| **Copilot Retrieval API** | An httpcalls sample against the Retrieval API | Permission-trimmed search with no ingestion, but it needs delegated `Files.Read.All` and `Sites.Read.All`, a Copilot licence, and is limited to 200 requests per user per hour. Not shipped |

---

## Work IQ MCP, not recommended

[Work IQ MCP](https://learn.microsoft.com/en-us/microsoft-365/copilot/extensibility/work-iq/mcp/overview) (page
updated 2026-11-18) is Microsoft's one-endpoint MCP server with generic tools, authenticated by Entra OAuth discovery
(`/.well-known/oauth-protected-resource`). EDDI's [MCP client](mcp-client.md) can use it with a `PER_USER` connection
and no new Java. It is an option, but this recipe does not recommend it. Facts below are from Microsoft's pages as of
2026-12-07; the preview product changes, so re-check them before deciding:

- **It is metered.** Its [enable page](https://learn.microsoft.com/en-us/microsoft-365/copilot/extensibility/work-iq/enable-work-iq)
  (updated 2026-06-25) lists a usage-based billing plan in Copilot Studio, with an Azure subscription and resource
  group, as a prerequisite, and the Work IQ API is billed in Copilot Credits. Setup also needs a Global Administrator to
  create the Work IQ service principal once.
- **It is delegated-only.** The [permissions page](https://learn.microsoft.com/en-us/microsoft-365/copilot/extensibility/work-iq/permissions)
  (updated 2026-10-30) lists delegated scopes only, no application form, so it shares this recipe's identity
  limits and gains nothing over it there.
- **Its scopes are broad and need admin consent.** `WorkIQ.Read`, `WorkIQ.Act` and `WorkIQAgent.Ask`, each marked
  as requiring admin consent, cover mail, calendar, files, people, chat and sites for the user. The overview calls
  them "broad" and counts four where the permissions page lists three, so the source itself is inconsistent. This
  recipe runs on `Files.Read` or the Selected scopes, and the generic `fetch`, `retrieve` and `ask` tools cannot be
  bounded that way.
- **It has write tools.** The [tool reference](https://learn.microsoft.com/en-us/microsoft-365/copilot/extensibility/work-iq/mcp/tool-reference)
  (updated 2026-11-20) includes `create_entity`, `update_entity`, `delete_entity` and `do_action` (for example
  `sendMail`). A tenant policy blocks mutations by default, but a model holding a mail-reading tool and a send action
  is the exfiltration shape [Google Workspace](google-workspace.md#read-plus-send-is-an-exfiltration-channel--so-the-recipe-drafts)
  warns about. EDDI's [tool approval](hitl.md#tool-level-approval-gating) can gate those calls if you do use it.
- **`retrieve` is in public preview.**

Choose it if you already pay for Work IQ and want one tool across mail, chat and files; otherwise prefer the
httpcalls recipe. Community Microsoft 365 MCP servers run as third-party code holding user tokens, so they are not
documented here as an option.

---

## Limitations

- **No file contents**, for the reasons [above](#why-it-cannot-read-file-contents).
- **Search is the OneDrive search**, which matches names and indexed text; results depend on what Microsoft has
  indexed and are not exhaustive. Apostrophes in a query break the OData literal.
- **Nothing here was run against Microsoft Graph.** The configs are checked for shape by the unit sweep, not for
  behaviour: try each tool once with a real account before you rely on it.
- **The `$top` and `$select` keys were not tried against Graph.** EDDI may send them percent-encoded (`%24top`),
  which Graph normally accepts; if a tenant rejects them, rename the keys in the httpcalls file.
- **Fixed page size** of 10: change `$top` in the httpcalls file. `maxResponseSizeInBytes` cuts a longer body at that
  length, which can leave truncated, invalid JSON for the model to read.
- **Throttling.** Graph answers `429` or `503` with `Retry-After`; the tool call fails with that status and the model
  may retry. EDDI does not queue.
- **Revocation is local.** Unlinking deletes EDDI's grant but does not revoke the token at Microsoft; users who want
  that remove the app under their account's apps and permissions.
- **Not for group conversations or scheduled work**, see [Connections → Limitations](connections.md#limitations).
