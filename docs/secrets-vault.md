# Secrets Vault

EDDI includes a built-in secrets vault for managing sensitive values like API keys, tokens, and passwords. Secrets are encrypted at rest, referenced via URI syntax, and automatically scrubbed from logs and API exports.

## Architecture

```text
┌─────────────────┐     ┌──────────────┐     ┌───────────────────┐
│  Configuration   │────>│ SecretResolver│────>│  VaultSecretProv.  │
│  (JSON configs)  │     │  (resolves    │     │  (envelope crypto  │
│  ${vault:..} │     │   at runtime) │     │   + persistence)   │
└─────────────────┘     └──────────────┘     └───────────────────┘
                                                       │
                                              ┌────────▼────────┐
                                              │  EnvelopeCrypto  │
                                              │  (AES-256-GCM +  │
                                              │   PBKDF2 KEK)    │
                                              └─────────────────┘
```

### Core Components

| Component                              | Package            | Purpose                                                         |
| -------------------------------------- | ------------------ | --------------------------------------------------------------- |
| `SecretReference`                      | `secrets.model`    | Value object: `tenantId/keyName` URI parsing                    |
| `EnvelopeCrypto`                       | `secrets.crypto`   | AES-256-GCM encryption with envelope key wrapping               |
| `ISecretProvider`                      | `secrets`          | SPI for reading/writing encrypted secrets, plus `seal`/`unseal` |
| `SealedDataRotationParticipant`        | `secrets`          | SPI joining DEK rotation's sweep — implemented by anything else that stores `seal`-ed data |
| `VaultSecretProvider`                  | `secrets.impl`     | Production implementation with envelope crypto + persistence    |
| `SecretResolver`                       | `secrets`          | Resolves `${vault:...}` references to plaintext at runtime  |
| `IRestSecretStore` / `RestSecretStore` | `secrets.rest`     | JAX-RS endpoints for secret CRUD and key rotation               |
| `SecretScrubber`                       | `secrets.sanitize` | Removes plaintext secrets from export payloads (leaves `${vault:...}` references intact) |
| `SecretRedactionFilter`                | `secrets.sanitize` | Regex-based log redaction for API keys and tokens                |
| `ISecretPersistence`                   | `secrets.persistence` | DB abstraction (MongoDB default, PostgreSQL via profile)        |

## Secret References

Secrets are referenced in configuration JSON using the vault URI syntax:

**Short form** (uses `default` tenant):
```text
${vault:keyName}
```

**Full form** (explicit tenant):
```text
${vault:tenantId/keyName}
```

- **tenantId** — tenant namespace (e.g., `default`, `acme-corp`)
- **keyName** — the secret name (e.g., `openai-api-key`). Dots are part of the name (`setup.demo.apiKey`). In an httpcall a name with two dots in a row, or a dot at either end, is refused: the template engine does not keep it as written. The same holds for a variable name

### Where Vault References Work

| Configuration Type                    | Fields Resolved                        |
| ------------------------------------- | -------------------------------------- |
| **HTTP Calls** (`httpcalls.json`)     | URL, headers, body, query parameters; a secret restricted by `allowedHosts` only as the credential of a header or query parameter, unless it [allows more](#where-in-an-httpcall-a-secret-may-go-sendasdata) |
| **LangChain** (`langchain.json`)      | The provider's credential parameters only — see below |
| **RAG** (`rag.json`)                  | `embeddingParameters.apiKey`; `storeParameters` |
| **Property Setter** (`property.json`) | Values with `scope: secret` auto-vault |
| **MCP Calls** (`mcpcalls.json`) | `apiKey` |
| **A2A peers** (`a2aAgents` in `langchain.json`) | `apiKey` |
| **RAG** (`rag.json`) | Embedding-model and vector-store parameters |
| **Channel integrations** | Slack `botToken` and signing secrets |

### Model parameters: credentials only

In the parameters of a chat model (an LLM task, a cascade step, a judge model, a guardrail or summarizer model), of an embedding model and of a vector store, a `${vault:…}` reference may sit **only in a parameter that carries a credential**. Anywhere else the resolved value is sent as data — in the request body or the URL — and comes back: in the provider's "model `sk-…` does not exist" error, which reaches the conversation's `taskErrors` and the server log, and in the `gen_ai.request.model` span attribute and the `model` meter tag. An editor with a working key of their own could otherwise read any secret of the vault back by writing its reference into `modelName`.

| Provider type | Parameters that may hold a reference |
| --- | --- |
| `openai`, the OpenAI-compatible presets, `openai-compatible` | `apiKey`, `customHeaders`, `customQueryParams` (for a gateway that authenticates with a query key such as `?api-key=`). For a secret restricted to hosts, which entries of the two maps may hold it is a [further rule](#where-in-an-httpcall-a-secret-may-go-sendasdata), for every provider |
| `anthropic`, `gemini`, `mistral` | `apiKey`, `customHeaders` |
| `azure-openai` | `apiKey`, `nonAzureApiKey`, `customHeaders` |
| `huggingface` | `accessToken` |
| `jlama` | `authToken` |
| `ollama`, `bedrock`, `gemini-vertex` | `customHeaders` (Bedrock and Vertex authenticate through the cloud credential chain) |
| `oracle-genai` | none |
| Embedding `openai`, `azure-openai`, `mistral`, `cohere`, `gemini` | `apiKey` |
| Embedding `ollama`, `bedrock`, `vertex` | none |
| Vector store `pgvector` | `user`, `password` |
| Vector store `elasticsearch` | `apiKey`, `userName`, `password` |
| Vector store `qdrant` | `apiKey` |
| Vector store `mongodb-atlas` | `connectionString` |
| Vector store `chroma`, `in-memory` | none |

A reference anywhere else — `modelName`, `model`, `deploymentName`, `baseUrl`, `region`, … — is refused before anything is resolved: the model is not built, and the error names the parameter, never its value. Two stages apply. **When a configuration is written** — `PUT`/`POST`/`PATCH`, a duplicate or a ZIP import — a `${vault:…}` written literally into such a parameter is a **400** naming the field. An agent upgrade or sync applies the same check per resource: the offending extension is not written and is listed as failed, and the upgrade answers **207 Multi-Status** with the rest applied, so check the failures in the response body. The literal text is all that stage sees: a `${vars:…}` is accepted there, even one whose value is a reference. **When the model or store is built**, after `${vars:…}` expansion, the same rule is applied again, so a variable that expands to a reference is refused then, on the turn or request that builds it. A merge import over a stored version that breaks the rule is refused: that resource is not replaced — a rollback could not restore it — and the merge writes made before it are rolled back, which can append restoring versions. The prompts (`systemMessage`, `prompt`) are never resolved and may quote reference-shaped text. A configuration stored before this rule is refused when its model is built; move the secret into the credential parameter, or put a literal (or a `${vars:…}` holding one) where the reference was.

A knowledge base's search, chunk, evaluation and ingestion-status endpoints never return an embedding model's or a vector store's own error text: they answer with one of a few fixed sentences (rejected credentials, unknown model, rate limit, a store error, an operation the store does not support, or a generic one pointing at the server log — see [RAG](rag.md)). The full failure goes to the server log only, and that log line is scrubbed of the knowledge base's own secrets by value — what its references resolve to and the literal value of each credential parameter — and of credential shapes.

A provider may still echo a credential in its error — a gateway quoting the query key it rejected, say. The plaintexts a chat model was built with are therefore removed **by value** from the task-error digest (`taskErrors`), the audit and streaming failure summary, and `llm:error:<taskId>`, before the pattern redaction that catches only recognisable key shapes; those digests also replace every URL with `[url]`. Each plaintext is captured where its reference is substituted — for chat models, embedding models and vector stores alike — so several references in one value are scrubbed as the separate secrets they are, and `prefix-${vault:key}` yields the secret, not the whole value. Every failure a client raises is tied to the credentials that client was built with, and each of those outputs is scrubbed with the credentials of the failure it describes: a model evicted, or a key rotated, while a request was running still has the old key removed from its error, with no dependence on when the client is garbage-collected. A knowledge base applies its short-credential rule to those values too. A credential shorter than 8 characters cannot be replaced everywhere without mangling ordinary text. On the chat error paths a message that contains one of 4 to 7 characters anywhere — on its own or joined to other text — is withheld whole; in the deployment-wide set a value under 4 characters **cannot be covered**, because withholding every error containing some two- or three-character string would hide nearly every failure — but the failing model's own credential is pinned to its failure, so a short one withholds that failure's text whatever its length. A knowledge base fails safe instead: when any of its embedding or store credential parameters (not `user`/`userName`) holds a value shorter than 8 characters, the server log line for a failure of that knowledge base carries only the classes of the cause chain and the knowledge base, never a message from it — also when the top-level message is empty, since a cause can quote the credential. For any other knowledge base, the log gets every message of the cause chain redacted, never the exception object. Neither case changes what a caller sees: the fixed sentence above. **Remedy for a log without messages: use a vault reference to, or a literal of, a credential of 8 characters or more.**

Deploying an agent whose LLM configuration carries a reference outside a credential parameter — of the task, a cascade step, the judge model, or a `classifier`/`judge` guardrail (judged against the guardrail's own `provider`) — fails at deploy, naming the field (in the server log, and as `DEPLOYMENT_FAILED`), rather than on the first turn. A reference reached through a `${vars:…}`, and a knowledge base's embedding or store parameters, are only judged when the model or store is built.

**Upgrade note.** Configurations saved before this rule that hold a `${vault:…}` (or a `${vars:…}` expanding to one) in any other parameter stop working: the LLM task's deploy fails, or its turn fails with the error above; a knowledge base's search and ingestion fail with it. Typical cases are a tokenised URL in `baseUrl`, a secret model or deployment name, a vaulted `database` or `indexName`. To find them, search the stored configurations for `${vault:` and `${eddivault:` outside the keys in the table — for example `GET /llmstore/llms/{id}` and `GET /ragstore/rags/{id}` per configuration, or, for secrets without `allowedHosts`, the startup `[SECURITY]` WARN of `UnrestrictedSecretsCheck`, which names the configurations referencing each — and global variables whose value is a reference. Move the secret into a credential parameter (a token that was part of a URL into a credential header, or `customQueryParams` on the OpenAI types), and put a literal where it was.

In an HTTP call, a vault reference is resolved **only where the configuration wrote it**: in the
template of that URL, header, body or query parameter, or as the value of a property the template
names that EDDI itself auto-vaulted (`Bearer {properties.apiKey}` holding
`${vault:<agentId>.u<userHash>.<nonce>.apiKey}`).
The same
applies to `${eddivault:…}`, `${connection:…}` and `${caller:…}`. A reference that arrives through
conversation data — user input, a model reply, an API response, client context — refuses the call
instead of being resolved, with an error naming the field. Grants are checked at deploy time, so
without this rule a user could have a template substitute any secret of the tenant. One case differs
in outcome, not in rule: on the LLM tool path, a model argument written into a guarded JSON request
body by an ordinary substitution (`{name}`, inside a string or outside one) has its `{` sent as a
JSON escape, so a reference it holds reaches the API as literal text and is neither resolved nor
refused. An argument the body reads raw through `{json:…}` is printed unescaped, so one that could
form a reference there refuses the call instead (see the tool-argument section of the HTTP calls
guide).

**Who typed it does not matter.** The rule is about where the reference came from, not who wrote
it, so there is no way to make a conversation-supplied reference acceptable: an admin pasting
`${vault:openai-prod}` into a chat, a model copying one out of a configuration it read, and a
reference in a tool call all arrive as conversation data and are never resolved: refused, or on the
guarded tool path above sent as literal text. The refusal error
says so, and says what to do instead: **send the credential's NAME in a field the endpoint documents
for that, or edit with a partial update that does not repeat the credential — never a reference.**
For creating an agent over REST that field is [`vaultKeyName`](#reusing-one-key-across-agents): a
bare name (`"openai-prod"`) with `apiKey` left empty requires the entry to already exist and points
the new agent at it. A bare name contains no `${…}`, so this guard has nothing to refuse, and the
[deploy-time grant check](#agent-grants-allowedagents) still applies: a new agent is not yet on a
restricted secret's `allowedAgents`, so its first deploy is refused and explained, and an administrator
grants it (see [New agents always need adding](#new-agents-always-need-adding)). Both tools the
Platform Operator writes agents with, `setupAgent` and `createApiAgent`, carry `vaultKeyName` for exactly
this reason. The operator cannot read the vault and does not grant: it asks the admin for the name,
reports a `VAULT_GRANT_MISSING` refusal, and points at the Manager's grant dialog. It must not set
`grantReferencedSecrets` (the admin opt-in described there) even though that field is part of the
setup body schema it is generated from.

For a tool call that needs a human's approval, the same refusal is made **before** the approval is
requested: a call certain to be refused is returned to the model with the explanation instead of
being put in front of a person (see [Request pinning](hitl.md#request-pinning--approval-binds-to-a-request-not-a-tool-name)).

This holds through `${vars:…}` as well. A global variable may itself hold a vault or connection
reference, so a `${vars:…}` the configuration wrote still resolves through to the secret, while one
that arrived through conversation data refuses the call — the check runs again after variable
expansion, against the configured template expanded the same way.

Because agent-secret grants are checked at **deploy** time, a global variable that resolves to a
secret can be used to redirect a deployed agent's credentials past that check by editing the
variable after deployment. To close that, **only an `eddi-admin` may store a global variable whose
value contains a `${vault:…}`, `${eddivault:…}` or `${connection:…}` reference** — a non-admin
editor writing such a value is refused with `403`. Plain-literal variables are unaffected, and
callers on a deployment with authentication disabled are out of scope (there is no editor/admin
distinction to enforce).

A literal is still a way to empty a reference. An OAuth connection's client secret (or JWT
private key) that, after `${vars:…}` expansion, is empty or anything but one `${vault:…}`
reference names no secret whose grant could be checked, so for an agent, or for work that runs
without one, its tokens are refused (`INVALID_CONFIGURATION`) — including a token still in the
grant store, minted while the variable named a secret. And an MCP server's `apiKey` may not
receive a `${caller:…}` reference from a variable, which any editor may write: only an author
role may save `${caller:token}`, and only where it is written, as in an HTTP call's header.

The auto-vaulted-property case rests on **provenance, not on what the value looks like**. A
`scope: secret` instruction stores its vault reference as an ordinary conversation property, so the
string `${vault:<agentId>.u<userHash>.<nonce>.apiKey}` is one anything that can write a property could produce — a
`valueString` of `{memory.current.input}` and a user who types it, a model reply, an API response
copied into a property. The property therefore carries an `autoVaulted` marker, written by the
auto-vaulting code and by nothing else, and the reference is resolved only when that marker is
present. On top of it the reference must still name this agent, this user and the property the
template reads, **under this conversation's own tenant**.

That tenant is `default`, unless the conversation property `tenantId` asks for another. Any
`property.json` can set that property, so with [workspaces](workspaces.md) enforced it is honoured
only when it names the tenant of the **agent's own space**; anything else (another space's tenant,
an administrator-made tenant, an agent whose space cannot be read) is ignored with a WARN and the
secret goes to `default` — a designer cannot write into the vault of a space they are not a member
of. Without workspace enforcement every editor already reaches every tenant, and the property is
honoured as before. The reference check accepts the conversation's own slot under `default` or
under the requested tenant.

Every auto-vaulted write gets **its own slot**, `<agentId>.u<userHash>.<nonce>.<property>` — the
user hash is a truncated SHA-256 of the user id (the id itself never enters the vault), the nonce
makes each write unique. The slot used to be `<agentId>.<property>`, one per agent, so every user and
conversation of the agent shared it and the last writer's secret was what everyone's reference
resolved to. Because slots are no longer overwritten they are deleted explicitly: when their
conversation is permanently deleted, and on GDPR erasure (which reports `autoVaultedSecretsDeleted`).
Overwriting the property keeps the previous slot, because undo restores the previous reference;
conversation deletion sweeps every slot the conversation's undo history and redo cache still point
to. If the vault cannot delete them, the conversation is **not** deleted (the request fails, the
retention sweep retries on its next run), and a GDPR erasure keeps the user's conversations and
reports both steps failed — the snapshots are the only record of a custom tenant the slots live
in, so a retry needs them. A legacy `<agentId>.<property>` reference in an older conversation is
still accepted, and never deleted by this cleanup — it may back other users' conversations.

The slot shape is **reserved**: the GDPR sweep recognises a user's slots by name, so
`PUT /secretstore/secrets/{tenant}/{key}` and agent setup's `vaultKeyName` reject a key name in the
form `<agentId>.u<16 hex>.<12 hex>.<name>` with `400`.

The same rule covers the builder parameters of an LLM task (`modelName`, `baseUrl`, …) and of its
cascade steps and judge model: they are resolved against the vault after templating, so a reference
conversation data put into one fails the turn instead of being resolved. A data-supplied
`${vars:…}` is refused there too, because the registry expands it later. The prompts
(`systemMessage`, `prompt`) are never resolved and may carry reference-shaped text.

A property with no marker is refused, which includes one stored in a conversation that began before
this marker existed: an unmarked property and one written from conversation data are the same thing
on disk, and accepting the pair would leave the case the marker exists to close open. Re-running the
`scope: secret` instruction — having the user supply the secret again, or starting a new
conversation — marks it.

A configured reference that **cannot** be resolved — no such secret, the provider failed, or the
vault is disabled — also refuses the call, naming the field and the reference. The literal
`${vault:name}` is never sent as a credential: it would come back as the API's own "invalid key",
with nothing naming the cause.

The plaintext EDDI substitutes — a vault secret, a connection credential, the caller's token — is
also removed by value from the response before it reaches conversation memory, template data, the
LLM tool result or the log. Error bodies are redacted in full. A success body is data, so it is
handled more carefully: a secret of 8 characters or more is removed from its text, a shorter one only
where a JSON value is exactly the secret, and a number is never rewritten digit by digit.

The search also covers the secret's common **encodings**, because an API that reflects a header does
not always reflect it verbatim. For a secret of 8 characters or more, wherever its plaintext is
searched — success body text, string values of a JSON success body, response header values, the
error body — these forms are removed as well:

| Encoding | Forms |
| --- | --- |
| base64 of the UTF-8 bytes | standard and URL-safe alphabet, each with and without `=` padding |
| percent-encoding | a space as `+` or `%20`; hex digits upper or lower case; `~` escaped or literal |
| JSON string escaping | `"`, `\` and control characters escaped; `/` escaped or not; non-ASCII literal or as `é` / `é` |
| HTML entities | `& < > " '`, with `&quot;` or `&#34;` and `&#39;`, `&#x27;`, `&#039;` or a literal `'` |
| a whole `Basic <base64>` credential | also the decoded `user:password` and the password (each only if 8+ characters); the username alone is not a secret and stays |

A secret shorter than 8 characters (but at least 4) has the same encoded forms removed only where a
JSON value **is** one of them, never inside other text; below 4 characters only the plaintext itself
is matched. Every encoded form is at least as long as the value, so the floor bounds the forms too.

**Not covered:** a reversed or otherwise transformed value, other encodings (hex, base32, double
encoding, `encodeURIComponent`'s unescaped `!'()*`), and a secret whose base64 sits inside a *longer*
base64 blob — `base64(user:secret)` does not contain `base64(secret)`, because base64 works in
three-byte groups and everything in front of the secret shifts the alignment. So a `BASIC`
connection's header is found verbatim, as its base64 token and through its decoded password, but a
base64 blob that merely *contains* a secret among other data is not. This redaction protects later
readers of a conversation — team members, exports, logs — from a secret an API echoes back by
accident. It is not a defence against the target server, which received the secret anyway, nor against
the author of a call who has that server re-spell it. That is why a secret restricted to hosts is sent as anything
but a credential only when it [allows it](#where-in-an-httpcall-a-secret-may-go-sendasdata).

The plaintext EDDI substitutes is redacted by value from everything it records about the request:
the request record in conversation memory, the HITL approval preview and the request log line. The
log line is built from the request's raw components and redacted *before* it is shortened, so a
secret carrying a newline, or one longer than the log's body limit, cannot survive the formatting.

### Resolution Behavior

Vault references are resolved **at runtime** when the task executes, never stored as plaintext in conversation memory. The resolution flow:

1. Task reads configuration containing `${vault:...}` reference
2. `SecretResolver.resolveValue(value, access)` finds the vault URIs and checks each secret's [agent grant](#agent-grants-allowedagents) against `access`, the agent (or other caller) it resolves for, before anything else, the cache included
3. `VaultSecretProvider.resolve()` decrypts and returns the plaintext
4. Plaintext is used for the operation (e.g., HTTP call header)
5. **Plaintext is NOT stored in memory** — only the vault reference persists

**Caching:** Successfully resolved secrets are cached in a Caffeine cache (configurable TTL), and so is each secret's grant. Both are keyed on the secret alone and the grant is checked for the asking agent on every resolution, so a value one agent put in the cache is never handed to another agent the grant leaves out. A value write (a rotation or a delete) evicts both; a grant-only write evicts the grant alone and leaves the cached value in place, since the value did not change. Either eviction runs on the node that made the write and, through the cluster's secret-changed event (marked grant-only for a grant write), on every other node once the event reaches it; a node that misses the event keeps a grant for at most its cache TTL (`eddi.vault.cache-ttl-minutes`). Failed resolutions are **never cached**, ensuring newly created secrets resolve immediately without waiting for cache expiry.

### When a reference does not resolve

A reference that cannot be resolved is never sent: the LLM task or API call that carries it fails instead. The error names the reference **and the tenant it was looked up in**, because the short form has an implicit one — `${vault:api-key}` always means tenant `default`, so a secret stored under tenant `eddi` is not found by it:

```text
API call 'weather': header 'X-Api-Key' references ${vault:api-key} (no tenant given, so tenant 'default'),
which could not be resolved: no secret named 'api-key' exists in tenant 'default'. A reference without a
tenant always looks in tenant 'default'; for a secret stored in another tenant write ${vault:<tenant>/api-key}.
Refusing to send the unresolved reference.
```

For an API call the reason is specific: no such secret in that tenant, no vault configured (`EDDI_VAULT_MASTER_KEY`), a reserved name, or the vault could not read the secret. All but the last are configuration problems, and so is a secret sent to a host its [`allowedHosts`](#destination-allow-list-allowedhosts) does not name. When one of them stops an agent's `CONVERSATION_START` turn, `POST /agents/{agentId}/start` answers `422` with `{"error": "agent_misconfigured", "message": "..."}` instead of a bare `500`, so a client can tell "fix the agent" from "the server failed". A vault that could not be read is still a `500`. Messages carry names only, never a value.

### Editing a configuration that holds a reference: PATCH, not echo

A stored configuration carries your credential **references**, not secrets — `GET /llmstore/llms/{id}` returns `"apiKey": "${vault:anthropic-api-key}"`. Editing it by reading the document and sending the whole thing back with `PUT` therefore means *sending a reference back*, and that is the one thing a caller that is not a human at the Manager should not do:

- An agent's API call (the Platform Operator's tools are such calls, generated from EDDI's own OpenAPI spec) resolves `${vault:…}` in its rendered request **just before sending**. A document body that echoes a reference it read would reach the store as the **plaintext secret** — written into a new, exportable configuration version.
- It never gets that far: the reference in the body was not written by the call's own configuration, so the check above refuses the call. That is correct, and it is deliberately **not** relaxed with an "unchanged from the stored document" exemption — the check does not know the target document, and what the model read back is itself conversation data.

The way through is to not send what does not change. `PATCH /{store}/{id}?version=N` with `Content-Type: application/json-patch+json` applies an [RFC 6902](https://www.rfc-editor.org/rfc/rfc6902) JSON Patch to version `N` and stores the result as a new version (returned in `Location`, like `PUT`):

```bash
curl -X PATCH "$EDDI/llmstore/llms/$ID?version=2" \
  -H "Content-Type: application/json-patch+json" \
  -d '[{"op":"replace","path":"/tasks/0/parameters/modelName","value":"claude-sonnet-5-5"}]'
```

The reference already in the document is untouched, and a patch that tried to *introduce* one is refused by the same check as any other call — so a caller restricted this way can edit everything in the document **except** its credentials. `add`, `replace`, `remove` and `test` all work; `test` makes an edit conditional on what it expects to find.

| Outcome | Status |
| --- | --- |
| New version stored | `200`, `Location` of the new version |
| `N` is not the current version | `409`, the current resource URI in the body — nothing is applied |
| Not a patch, an unknown operation, a `test` that does not hold, a path that does not resolve, or a patched document the model rejects (unknown field, wrong shape) | `400` with the reason |

The patched document goes through the same strict parse and the same pre-write checks as a `PUT` body, so nothing a `PUT` would refuse can be stored this way. Available on `llmstore/llms`, `apicallstore/apicalls` and `mcpcallsstore/mcpcalls` — the stores whose documents carry references. A patch is limited to 256 KiB and 200 operations: it is a diff, not a document.

## Secrets that belong to a space

With [workspaces](workspaces.md) enforced, writing to the vault stays with
`eddi-admin` — but every personal and team space also has a tenant of its own,
which the space's members manage without an administrator
(`/spacestore/secrets?space=…`, or the Manager's **Workspaces** page). An agent
references such a secret explicitly, as `${vault:<tenant>/<key>}`, with the
tenant id every response names. Deploying an agent that references a space's
tenant requires the deployer to be a member of that space; the grant check below
applies on top. See [Secrets and variables that belong to a space](workspaces.md#secrets-and-variables-that-belong-to-a-space).

## Agent Grants (`allowedAgents`)

Every stored secret carries an `allowedAgents` list — the agent IDs permitted to use it, or `["*"]` for all agents. It is checked **twice**: when an agent is deployed, so a misconfigured agent does not come up, and **whenever a secret is resolved**, so the grant holds on a cluster and as soon as a narrowed grant reaches each node's cache (immediately through the cluster's secret-changed event, at the latest after the cache TTL). What a violation costs is set by [the enforcement mode](#modes) — blocked, logged, or not checked at all.

**Nothing is granted by default.** Under `enforce` (the shipped default) a `PUT /secretstore/secrets/{tenantId}/{keyName}` that *creates* a secret must carry `allowedAgents` — the agent ids, or `["*"]` to grant every agent out loud — and a create without it is a **400** that says so. A secret used to be granted to every agent by a default three layers down when the field was left out; that is the one grant an operator running in enforce mode has said they do not want applied silently. The provider itself refuses a create without a grant in every mode, so no code path reaches the old default: the setup wizard and the conversation auto-vaulting pass their lists explicitly (`["*"]` and the agent's own id respectively). Under `warn` and `off` the REST endpoint still fills in `["*"]` for an omitted list, since those modes have opted out of the control. A **rotation** may omit the list in every mode and keeps the stored grant — the Manager's rotate dialog relies on that, and it can never widen anything. A rotation that races a delete of the same key fails with nothing written rather than re-creating the key: re-created that way, it skipped the checks a create runs, and a rotation that named no host list brought it back sendable to any host. Store it again to create it. The grant endpoint (`PUT …/grant`) has always required the list. Of concurrent `PUT`s that create the same key, only the one that inserted it answers **201**; the others replace its value and answer **200**. Under grant enforcement `warn` or `off`, such a request that named no agent list keeps the stored grant instead of writing the `["*"]` default over it.

### Deploy time and resolution time

The **deploy-time** check runs once, before any user is affected: in `enforce` mode a misconfigured agent simply does not come up — and the API says why (see [When a deploy is refused](#when-a-deploy-is-refused)), not only the server log. It is the one you normally meet.

It cannot be the whole control. On a cluster it reads the shared deployment records and its own node's runtime registry, and two deployments slipped past it ([#1179](https://github.com/labsai/EDDI/issues/1179)): one that passed the gate on another node after the secret's grant was written or narrowed, and one made with `autoDeploy=false` on another node, which no shared record names. An agent deployed before its grant was narrowed also used to keep resolving the secret until it was redeployed. So `SecretResolver` checks the grant **again at every resolution**, for the agent it resolves for, before its own cache and before every cache downstream that holds a client built from a secret — chat and embedding models, embedding stores, MCP sessions, A2A peers and connection tokens are all keyed on the configuration and shared by every agent that uses it. Refused under `enforce`, the resolution fails with a message naming the secret, the asker and what fixes it — the `POST …/grant/agents/{agentId}` call when the asker is an agent, a grant open to every agent (`["*"]`) when it is work that runs without one (knowledge-base ingestion and inspection, group-level models) — and the counter `eddi.vault.grant.refusals` counts it. What that does to the turn depends on what needed the secret: the LLM task, an HTTP call or a connection fails the turn; a cascade step escalates to the next step, and the turn fails only when no step is left; an MCP server or A2A peer is left out of the agent's tools, with the refusal logged; a guardrail whose model is refused cannot decide, so its `failMode` applies and the refusal is logged in full. Under `warn` it is logged (once per secret and agent within an hour) and resolved; under `off` neither check runs. A reference to a secret that **does not exist** is refused under `enforce` and `warn` where a downstream cache would otherwise serve a client built from its old value — as a configuration error (`400` where it reaches a REST caller), not as a grant refusal, and not counted as one. Under `off` nothing is checked. A refusal that escapes a REST endpoint (the knowledge-base inspection, search, evaluation and delete endpoints, a connection used directly) is answered with `403`. On an agent's `CONVERSATION_START` turn, `POST /agents/{agentId}/start` answers in its own `{"error", "message", "retryable"}` envelope and creates no conversation: `403 secret_not_granted` when the grant leaves the agent out, `422 agent_misconfigured` when the secret does not exist (an LLM task's key that was deleted, for example), and `503 secret_changing` (retryable, with `Retry-After`) when the secret was being changed or its grant could not be read. The message names the reference and the fix only for a caller with `eddi-admin`, or with `eddi-editor` and permission to view the agent; anyone else gets the code with a generic sentence. On a later turn the same refusal fails the turn (`conversationState: ERROR` and a task error that omits the reference; the server log names it).

A value the resolver reads from the vault, rather than from its own cache, is released only on a grant read from the vault with it, never on a cached grant: a node that missed the cluster's event for a narrowed grant then holds it only for values it still has cached.

Two differences from the deploy gate, both deliberate: a grant that **cannot be read** is refused at resolution (the deploy gate lets it through, because a refused deployment is an outage while a refused resolution is one failed turn and a leaked key cannot be taken back), and a secret that **does not exist** is left unresolved, as it always was, so the request fails rather than sending the literal reference.

#### On whose behalf a secret is resolved

The resolver has no way to resolve without naming the caller, so every place that resolves a reference has made a decision, and the compiler keeps it that way. There are three kinds (`SecretAccess`):

| Kind | Rule | Used by |
| --- | --- | --- |
| **agent** | the grant must list the agent, or be open to all (`["*"]`, empty or absent) | the agent's own configuration in a conversation: LLM tasks and every model they build (cascade steps and judge, guardrails, the tool-response summarizer, the rolling conversation summary), `httpcalls`, `mcpcalls` and the LLM task's MCP servers, A2A peers, RAG retrieval, connection credentials, and the scheduled **Dream** cycle (for the agent whose schedule it is) |
| **no agent** | the grant must be open to every agent | editor-written configuration that runs without an agent: knowledge-base ingestion, inspection and re-embedding (REST, schedules, file uploads; a re-embed's probe, vector removal and table drop), the MCP discovery probe of the configuration editor, and group-level models (SERVICE convergence judge, team lesson consolidation, group window and stance summaries). The same rule `ServiceJudgeVaultGrants` already applied to group judges, now applied where the value is resolved. The SERVICE judge keeps its own check as well, and that one ignores the enforcement mode: a judge whose key is no longer open to every agent reports *not converged* under `warn` and `off` too, so switching the mode does not bring it back — widen the grant |
| **outside agent grants** | the grant is not read | deployment infrastructure the agent grant has never governed: outbound HTTP proxy credentials, the system mailer, alert delivery, the audit checkpoint webhook ([publication](audit-ledger.md#publishing-checkpoints)), channel integrations (Slack, Teams, webhook and email-channel credentials), the token endpoint of an OAuth connection, and a pgvector store's catalogue lookups (does the knowledge base's table exist, its vector size), which hand nothing out and run next to the caller's own grant check of the store |

An agent access without an agent id (a memory that carries none) is not an exemption: it is treated as an agent no restricted grant names, so only secrets open to every agent resolve. A cached client shared by several agents (an MCP session, an A2A peer, an OAuth connection's token) resolves its own credential as *outside agent grants*, because the agent grant has already been read for the asking agent at the moment the client is handed out — at tool assembly, or when the connection is resolved — on every turn, cached or not. Two places read it a second time, so that an edit landing between the check and the use cannot slip through: an OAuth connection reads the grant of the credential that mints its token again after the token is obtained, and an MCP tool call carries the calling agent into the request, whose `${connection:…}` credential is resolved for that agent from the same connection document it sends.

**What this means for knowledge bases.** Ingesting into a knowledge base whose embedding or vector-store key is granted to specific agents only is refused, because ingestion runs for the knowledge base and not for any agent: an editor could otherwise point an embedding endpoint of their choosing at a key granted to someone else's agent. Grant such a key to every agent (`["*"]`), and restrict where it may go with [`allowedHosts`](#destination-allow-list-allowedhosts) instead. Retrieval in a conversation runs for the agent and needs only that agent on the grant.

The gate lives in `AgentFactory.deployAgent` — the one boundary every deployment path funnels through (REST administration, conversation-triggered deployment, the scheduled deployment poller). Placing it there rather than at each caller means it cannot be bypassed by reaching deployment through a different entry point.

What it scans: the agent document, the inline `config` and `extensions` of every workflow step, and the documents the steps name — LLM, httpcalls, MCP-calls, RAG and parser configurations (a parser's [`semanticFallback`](semantic-parser.md#semantic-fallback) names an embedding model and its key) — together with the connections and global variables those name. A step's inline configuration and parser documents used not to be read, so a reference placed there was used without being checked.

One path uses an agent's configuration without deploying it: a scheduled **Dream** consolidation reads the stored agent version (a pinned, never-deployed one included) and hands `userMemoryConfig.dream.parameters` to the model. It runs the same check against that exact version before the cycle starts, and refuses the cycle in `enforce` mode.

### Knowledge bases run outside an agent

A knowledge base's standalone endpoints — `POST /ragstore/rags/{id}/ingest`, search, document chunks, and the source run, preview, files and history endpoints — build its embedding model and vector store on the spot, outside any agent, so they resolve its secrets as `knowledge base ingestion`: work that runs for [no agent](#on-whose-behalf-a-secret-is-resolved). Under `enforce` such a resolution admits **only a grant open to every agent** (`["*"]`, or no list). A secret whose `allowedAgents` lists particular agents is refused for these endpoints, whoever calls them — an administrator, or an editor of an agent on the grant, included. Grant such a key to every agent and restrict where it may go with [`allowedHosts`](#destination-allow-list-allowedhosts) instead. Under `warn` the use is logged and let through; under `off` it is not checked. Unlike the deploy gate this fails **closed**: a grant, variable or connection that cannot be read refuses the call, because no later check would catch it. A `${vars:…}` is expanded and a `${connection:…}` followed, as at deployment. The retrieval an agent's own LLM task performs runs for that agent and needs only that agent on the grant.

The grant is asked **before** anything is opened, on every path: retrieval, search, ingestion and a removal check it before they read the store's catalogue, so under `enforce` a secret that is not granted is never sent anywhere. Deleting a knowledge base whose store secret is restricted to particular agents therefore does not remove its vectors then; the delete completes, says so in its answer, and the removal of what is on record is made by itself once the grant is opened, in the store it was recorded for: a global variable changed since has to lead there again. Documents ingested directly into a personal knowledge base are on record only after a permanent delete. What a permanent delete by somebody who may not open the store left is not retried: once the grant is open, a permitted caller repeats that delete. No list of agent ids is enough for the removal; when the secret is otherwise meant for particular agents, narrow the grant again once nothing else waits for it (see [rag.md](rag.md#configuration-management)). Under `warn` such a use is logged and goes ahead, and under `off` it is not checked, so the store is opened and the vectors are removed. Saving a knowledge base that names a *space's* secret needs membership of that space, see [workspaces.md](workspaces.md#secrets-and-variables-that-belong-to-a-space).

### Modes

Configured with `eddi.vault.grant-enforcement`:

| Mode      | Behavior                                                            |
| --------- | ------------------------------------------------------------------- |
| `off`     | No check at all — neither at deployment nor at resolution            |
| `warn`    | Violations logged at WARN; the deployment proceeds and the secret resolves |
| `enforce` | **Default.** Violations logged; the deployment is **blocked** and the resolution **refused** |

Two parsing rules, both deliberate:

- **An unrecognized value fails startup** rather than falling back to a default. `grant-enforcement=enforced` silently behaving as `warn` would turn one typo into a security control that is off while appearing on.
- **Absent or blank resolves to `enforce`**, the shipped default — never to something weaker. Turning enforcement down is always explicit.

### What counts as granted

At deployment, the check answers "is this provably ungranted?", and anything short of proof is treated as granted. (Resolution is stricter; see [Deploy time and resolution time](#deploy-time-and-resolution-time).) An agent is allowed when its `allowedAgents` list:

- contains the agent's ID, or
- contains the `*` wildcard, or
- is `null` or empty — an unset list means unrestricted, not "deny all"

At deployment, uncertainty likewise never becomes a violation: unreadable metadata or a disabled vault resolve to *allowed*. A check that cannot run must not be able to take agents down. It is not silent, though: a secret whose metadata read fails for any reason other than the secret not existing — the vault store unreachable, a corrupt row — logs a WARN naming the secret and the agent (`Could not verify the vault grant of … for agent '…'; treating it as granted`), and a store failure also counts in `eddi_vault_errors_count_total`. The preflight still reports `checked: true` in that case. At resolution it is the other way round (see [Deploy time and resolution time](#deploy-time-and-resolution-time)): unreadable grant metadata refuses the secret, so an agent deployed past that line still cannot resolve it until the store is readable again. That is about a secret's metadata. A **configuration** the check needs to scan and cannot read (the agent, a workflow, a connection) is reported as a violation, because skipping it could let an indirect reference through; in `enforce` mode it blocks the deployment.

A secret that **does not exist yet** is allowed at deployment too: it has no grant to check, and deploying first is a supported flow — [agent sync](agent-sync-guide.md) promotes a workflow to an instance that does not hold the source's secrets, then deploys it. No deployment check has seen the grant such an agent meets when the secret is created, so the creation is checked instead. Under `enforce`, `PUT /secretstore/secrets/{tenantId}/{keyName}` and the space-secret endpoint answer **409** to a create whose `allowedAgents` leaves out a deployed agent that already references the secret: add the agents to the list, or undeploy them first. A scan that could not read everything refuses as well — a listing that failed, or an agent whose configuration could not be read — because refusing a creation is a retry, while a value handed to an unread agent cannot be taken back. The scan covers every deployment recorded in the shared database plus the runtime registry of the node handling the request; it misses a deployment recorded on another node a moment after the records were read and an `autoDeploy=false` deployment on another node, which the resolver's check at resolution then catches. Under `warn` the create goes ahead and the same message is logged (and returned); `off` does not look. Naming the agent in `allowedAgents`, or granting the wildcard, needs no scan.

**Why a refusal and not only a warning.** The resolver refuses those agents at resolution too — but only on a node that runs `enforce` on a version that checks grants there. The vault is shared: a node in `warn` or `off`, or one running an earlier EDDI version (a node mid-upgrade, or the whole deployment after a **rollback**), would hand them the value, and a refused create is the one check that holds on every node, because the secret never reaches the vault. Where you can guarantee that every node enforces, set `eddi.vault.all-nodes-enforce-grants=true`: the create is then stored and the answer carries a `warning` field (the space-secret endpoint: an `X-Eddi-Warnings` header) naming the agents, so you can add them before a turn fails. Set it only if you will also not roll back to a version that does not check grants at resolution while secrets created that way exist — no running node can promise that for you. On a cluster each node advertises its mode in its presence record, and a live member that advertises anything but `enforce`, or nothing at all (an earlier version), keeps the refusal whatever the setting says; so does a member list that cannot be read.

**What the message names.** A space secret is written by a member of that space, who may not be allowed to see every deployed agent. The refusal or warning names only the agents the caller may view and counts the others, and it never names an agent whose configuration could not be read — whether that agent references the secret at all is unknown — but counts it. The server log names every agent. Updating a secret that already exists is not checked this way — narrowing an existing grant is reported by the grant endpoint's `agentsLosingAccess` warning.

### What is scanned

The agent document itself plus each workflow's LLM, HTTP-call, MCP-call, and RAG configurations are serialized and scanned for `${vault:...}` references. Each reference found is resolved to its secret metadata and tested against the deploying agent's ID.

### Upgrading to enforcement

On most deployments this control is inert, for two reasons worth confirming rather than assuming:

1. **No master key, no check.** With `eddi.vault.master-key` unset the vault is disabled and the checker reports no violations without looking at anything.
2. **Auto-vaulted keys are unrestricted by agent.** Every key the setup wizard vaults is stored with `allowedAgents = ["*"]` — written out by the wizard, which says why in its source: the agent being set up has no id yet. Their *destination* is restricted instead — see [Where a wizard key may be sent](#where-a-wizard-key-may-be-sent).

The deployments that *are* affected have **both** a master key and a grant an operator has deliberately narrowed. There, enforcement is a behavior change with no warning phase — the first symptom is an agent refusing to deploy. Before enabling it, run once with `warn` and confirm the log is free of both lines — the first written by the deploy gate, the second by the resolver:

```text
uses vault secret(s) it is not granted
is not resolved for
```

The resolver's line appears only when a secret is actually resolved, so exercise the agents (and any knowledge-base ingestion) that use the restricted secrets during the `warn` period, not only their deployment.

Then set `enforce`. To widen a grant instead, see below — or remove the reference from the agent's configuration.

### New agents always need adding

A grant lists agent **ids**, and an agent's id exists only once the agent has been created. So every **new** agent that uses a restricted secret — whether it comes from the Manager's wizard, the setup API, MCP `setup_agent`, a ZIP import, an agent sync, or the Platform Operator's activation — is not on the grant when it is first deployed, and in `enforce` mode that first deploy is refused. This is the check working as intended; the fix is to add the new agent to the grant before (or after) its first deploy. There are three ways, and every one of them is an explicit administrator action — nothing grants silently, and no MCP tool can change a grant:

1. **The Manager.** Deploying an agent — from the editor, its card or detail page, the creation wizard, or the import dialog — first runs the [preflight](#preflight-before-deploying). If a key the agent uses is restricted, a dialog names the key and who it is currently allowed for, and an administrator can **Add and deploy** in one step (a dry run first, then the append, then the deploy). Non-administrators see the same explanation and can copy the exact request for an administrator. The secret picker in each editor marks a restricted key with a lock badge, and says up front when the agent being edited is not on the grant yet.
2. **The setup API**, with `"grantReferencedSecrets": true` on `POST /administration/agents/setup` or `/setup-api`. After creating the agent and before deploying it, the new agent is added to the grant of every restricted secret it references; each change is written to the [audit ledger](audit-ledger.md). The flag is for `eddi-admin` only (anyone else gets **403**) and it never touches a secret that is open to every agent. The response lists the secrets it extended under `grantedSecrets`.
3. **The append endpoint**, `POST /secretstore/secrets/{tenantId}/{keyName}/grant/agents/{agentId}` — see [below](#adding-one-agent-to-a-grant).

Without any of these, the setup API still creates the agent and answers with its id **and** the structured failure, so the caller can grant and redeploy *that* agent — running the setup again would only create a second agent that is refused the same way.

### When a deploy is refused

A deploy refused by the grant check used to answer only `{"status":"ERROR"}`. The reason now travels with it, as a `failure` object, in two places:

- `POST /administration/{env}/deploy/{agentId}?version=N&waitForCompletion=true` — still **200** with `status: "ERROR"`, as every failed waited deploy has always answered, plus `error` (the message) and `failure`.
- `GET /administration/{env}/deploymentstatus/{agentId}?version=N&format=detailed` — `failure` next to `status`, for a caller who may edit the agent.

```json
{
  "status": "ERROR",
  "failure": {
    "code": "VAULT_GRANT_MISSING",
    "message": "Agent '0123456789abcdef01234567' v1 uses vault secret(s) it is not granted: default/gemini-api-key. A secret's grant (allowedAgents) lists agent ids, so an agent created after the grant was written is never on it and has to be added. Fix (eddi-admin): POST /secretstore/secrets/default/gemini-api-key/grant/agents/0123456789abcdef01234567 (add ?dryRun=true to preview), or add the agent to the key's grant on the Manager's Secrets page, then deploy again.",
    "secrets": [{ "tenantId": "default", "keyName": "gemini-api-key", "reference": "${vault:gemini-api-key}" }],
    "fix": {
      "addAgentId": "0123456789abcdef01234567",
      "endpoints": ["POST /secretstore/secrets/default/gemini-api-key/grant/agents/0123456789abcdef01234567"],
      "dryRunFirst": true
    }
  }
}
```

Only names and references are returned, never a value. Any other cause of an ERROR is reported as `code: "DEPLOYMENT_FAILED"` with a fixed message that points to the server log. The cause itself goes only to the log, because an exception message can carry a credential, a connection string or an internal path. The failure is kept in memory with the deployment status, so it does not survive a restart — a redeploy recomputes it — and the next successful deploy clears it. MCP `deploy_agent` returns the same code, secret names and fix, with a note that an administrator has to apply it. For a grant refusal, the server log line says the same thing as `message`.

### Preflight before deploying

`GET /administration/{env}/deploy/{agentId}/preflight?version=N` runs the deploy's grant check without deploying. It needs the same EDIT access as the deploy and never returns a value:

```json
{
  "agentId": "0123456789abcdef01234567",
  "version": 1,
  "enforcement": "ENFORCE",
  "checked": true,
  "ready": false,
  "grantIssues": [
    { "tenantId": "default", "keyName": "gemini-api-key", "reference": "${vault:gemini-api-key}",
      "grantsAllAgents": false, "allowedAgentCount": 2, "allowedAgents": ["89abcdef0123456789abcdef", "fedcba9876543210fedcba98"] }
  ]
}
```

- `ready` is `false` only when the deploy would be refused: `enforce` mode with at least one issue. In `warn` mode the issues are still listed and `ready` is `true`.
- `checked` is `false` when the check itself did not run — mode `off`, or it could not run at all. The deploy then goes ahead too, so the preflight reports `ready: true` rather than predict a refusal the deploy would not make. An agent configuration the check cannot **read** is different: it is reported as a violation (see above), so in `enforce` mode `ready` is `false`.
- `allowedAgents` — the ids on the grant — is returned to administrators only; an editor gets `allowedAgentCount`. The ids are not secret, but they map which other agents hold a credential, and only an administrator can change a grant anyway.

### Adding one agent to a grant

`POST /secretstore/secrets/{tenantId}/{keyName}/grant/agents/{agentId}` (`eddi-admin`) adds one agent and keeps everything already on the grant:

```bash
# Preview, then apply
curl -X POST "$EDDI/secretstore/secrets/default/gemini-api-key/grant/agents/0123456789abcdef01234567?dryRun=true"
curl -X POST "$EDDI/secretstore/secrets/default/gemini-api-key/grant/agents/0123456789abcdef01234567"
```

The answer has the same shape as the replacing `PUT …/grant` below, plus `changed`. It is:

- **idempotent** — an agent already on the grant answers `changed: false` and writes nothing;
- **never a narrowing** — a secret open to every agent (`["*"]`) is left exactly as it is (`changed: false`); appending an id there would turn "every agent" into "these agents";
- **safe under concurrency** — the write is a compare-and-set on the stored grant, retried on a conflict, so two administrators granting two new agents at the same moment both land. With the replacing `PUT` that is a read-modify-write in the client, and one of the two grants would be lost;
- **audited** — each change writes an audit-ledger entry (`taskType: vault`, `taskId: vault.grant.append`) with the actor, the secret, the agent, the previous and the new grant, and where it came from (`rest` or `setup`).

The reverse happens on its own. When an agent is **permanently** deleted (`DELETE /agentstore/agents/{id}?permanent=true`), its id is removed from every grant that lists it, in every vault tenant, with the same compare-and-set. Each removal is audited (`taskType: vault`, `taskId: vault.grant.revoke-deleted-agent`, origin `agent-delete`). A soft delete keeps the grants, so an agent that is restored is still granted. A grant is never widened by this: when the deleted agent is the only id on a grant, the id stays, because an empty list means every agent. Narrow or delete such a secret yourself if nothing should use it. The sweep is best-effort: it is skipped when the vault is unavailable or its tenants cannot be listed, and a tenant or a secret that fails is skipped while the rest continue, so a failed sweep can leave the deleted agent's id on a grant. Each failure is logged as a warning ("Could not remove deleted agent …"); check the log after a permanent delete, and remove any id that remains with the grant endpoints below. Ids left on grants by agents deleted before this existed are not removed.

### Changing a grant without the secret's value

Use **`PUT /secretstore/secrets/{tenantId}/{keyName}/grant`**. It replaces `allowedAgents` (and optionally the description) and **never touches the encrypted value** — no plaintext is accepted, and none is required:

```bash
curl -X PUT "$EDDI/secretstore/secrets/default/llm-api-key/grant" \
  -H 'Content-Type: application/json' \
  -d '{"allowedAgents": ["0123456789abcdef01234567", "89abcdef0123456789abcdef"]}'
```

This exists because `PUT /{tenantId}/{keyName}` — the other way to write `allowedAgents` — requires the plaintext value, and **by the time you need to widen a grant the plaintext is gone**, which is the point of having vaulted it. Before this endpoint, adding one agent to a list meant recovering the value from a backup or rotating the key, and the path of least resistance was to grant `["*"]` to everything — throwing away the only control that limits a secret's blast radius. The endpoint is on the same `eddi-admin` role as every other vault endpoint.

Three properties are worth knowing:

- **`allowedAgents` is required and must not be empty.** Unlike the store endpoint, an omitted list is a `400` rather than a silent default to `["*"]`, and so is `[]` — which every other layer reads as "unrestricted": on an edit, a field missing from a JSON body, or a list filtered down to nothing, must not be able to open a narrowed secret to every agent. Send `["*"]` to mean "all agents". A list that mixes the wildcard with agent IDs, such as `["*", "someAgent"]`, is stored as plain `["*"]`, because that is what it already means to the deploy-time check — so a grant never *reads* narrower than it behaves.
- **Concurrent edits can be refused instead of lost.** Every edit replaces the whole list, so two operators editing from what they each loaded would otherwise overwrite each other without either finding out — the later write quietly reinstating an agent the earlier one removed. Send the list you loaded as `expectedAllowedAgents` and the write is applied only while the grant is still that list (compared as a set; every spelling of the wildcard is equal). Otherwise the answer is **409** with the grant as it now stands, and nothing is written. A dry run checks the precondition too. An `allowedHosts` list in the same request is written only after the precondition has held, so a stale request changes neither list; an edit landing in the moment between that check and the grant write is still refused by the grant write, after the host list: that 409 has `hostsWritten: true` and says that the hosts were written and the agents and the description were not. Omitting the field keeps the old unconditional behaviour.
- **Absent means null.** Like every EDDI response, fields whose value is null are omitted — a secret that has never been rotated has no `lastRotatedAt` in the response, rather than `"lastRotatedAt": null`.
- **It is not a rotation.** `createdAt` and `lastRotatedAt` keep their values and the checksum is unchanged; all three are echoed back so you can see that for yourself. The `SecretResolver`'s cached grant **is** evicted — on this node at once, on the others when the cluster's secret-changed event reaches them, and on a node that misses the event when its cache TTL expires — so from then on every resolution is checked against the new grant. Only the grant is evicted: the value and the clients built from it are unchanged, so no other agent's MCP session or model is dropped. Deployments read the grant from the store, so the next deployment sees the new grant regardless. The append endpoint (`POST …/grant/agents/{agentId}`) does the same.
- **Narrowing a grant is reported, not silently applied.** The response lists every *deployed* agent that references the secret and is no longer granted it:

```json
{
  "reference": "${vault:llm-api-key}",
  "tenantId": "default",
  "keyName": "llm-api-key",
  "dryRun": false,
  "allowedAgents": ["0123456789abcdef01234567"],
  "previousAllowedAgents": ["0123456789abcdef01234567", "89abcdef0123456789abcdef"],
  "grantsAllAgents": false,
  "description": "LLM provider key",
  "createdAt": "2026-03-15T10:30:00Z",
  "agentsLosingAccessScope": "cluster",
  "agentsLosingAccess": [
    { "agentId": "89abcdef0123456789abcdef", "agentVersion": 3, "environment": "production" }
  ],
  "warning": "1 deployed agent(s) reference this secret and are not on the new grant list. Under eddi.vault.grant-enforcement=enforce they are refused the secret on this node now, and on the others as the change reaches them — the grant is checked whenever a secret is resolved — and their next deployment is refused too. …"
}
```

  Under `enforce` those agents **are** cut off: their next turn that resolves the secret fails, on this node at once and on the others as soon as the cluster's secret-changed event reaches them (at the latest after the cache TTL). That is why the change is reported at the moment you make it. Add `?dryRun=true` to get this answer **without writing anything**; that is how the Manager shows the warning before you commit rather than after. Every deployed *version* is considered, not only the latest, since an older version can be the one serving. The list is **advisory**: it covers every deployment recorded in the shared database plus the runtime registry of the node you are talking to — `agentsLosingAccessScope: "cluster"` says so — and `agentsLosingAccessComplete: true` means every one of those sources was read, not that every deployment in the cluster was seen. A deployment made with `autoDeploy=false` on another node, or one coming up on another node while the scan runs, is not in it. Those agents are refused at resolution all the same.

**In the Manager UI:** *Secrets* → the **Allowed Agents** column, or the **Access** action on a row. Agents are picked from a searchable list of the ones that exist (a raw ID can still be typed, for an agent not created yet), and a change that would strip access from a deployed agent shows the warning above and has to be acknowledged before it can be saved.

## Destination allow-list (`allowedHosts`)

The agent grant says *which agent* may use a key. It says nothing about *where* the key goes: an editor who may change an agent's LLM configuration can point `baseUrl` at a host of their own, keep `apiKey: ${vault:openai-key}`, and the deploy-time check passes because the agent *is* granted the key. `${connection:…}` closes this with its `baseUrlAllowlist`; `${vault:…}` had nothing.

A secret carries an **`allowedHosts`** list: the exact destinations it may be sent to. Under `enforce` (the shipped default) a create must say what it is — see [Required on a create](#required-on-a-create) below.

```bash
# At creation, with the value ...
curl -X PUT "$EDDI/secretstore/secrets/default/openai-key" \
  -H 'Content-Type: application/json' \
  -d '{"value": "sk-...", "allowedAgents": ["*"], "allowedHosts": ["api.openai.com"]}'

# ... or later, without it (the grant endpoint; eddi-admin, no plaintext needed)
curl -X PUT "$EDDI/secretstore/secrets/default/openai-key/grant" \
  -H 'Content-Type: application/json' \
  -d '{"allowedAgents": ["*"], "allowedHosts": ["api.openai.com", "eu.api.openai.com:443"]}'
```

- **Entries are exact `host` or `host:port`** — no scheme, no path, no wildcard, compared case-insensitively. `host` alone admits that host on any port; `host:port` admits only that port, where the destination's port is the one in its URL or the scheme default (443 for `https`, 80 for `http`). There is no suffix matching: `example.com` admits neither `api.example.com` nor `example.com.attacker.net`. At most 100 entries.
- **A restricted secret travels encrypted.** An entry names a host, not a transport, so `api.openai.com` would otherwise admit `http://api.openai.com` and the key would cross the network in the clear — to the right host, but readable by everything on the path. A secret with an `allowedHosts` list is therefore **refused for `http://` or `ws://` to any host other than loopback** (`localhost`, `127.0.0.1`, `[::1]`), even when the host is on the list; the refusal names the destination and the opt-out. This is the same rule, with the same loopback exemption, as a connection's [`allowPlaintextRemoteOrigins`](connections.md#plaintext-origins). A deployment that does send restricted secrets to an internal service over plain http (`http://vllm.internal:8000`, an in-cluster Elasticsearch) sets **`eddi.vault.allow-plaintext-remote-hosts=true`** (env `EDDI_VAULT_ALLOW_PLAINTEXT_REMOTE_HOSTS`), which accepts plaintext to a listed host — never to an unlisted one. Destinations without an http-family scheme (pgvector and Qdrant `host:port`, `mongodb://`) are not judged by scheme; their transport is the client's own configuration. A secret without a list is unaffected.
- **A `${connection:…}` is held to the secrets behind it.** A STATIC connection's `valueTemplate` and a BASIC connection's `passwordRef` name vault secrets with lists of their own; when the connection is resolved for a call, every one of them is checked against that call's target — after the connection's `baseUrlAllowlist`, and after `${vars:…}` expansion — before anything is decrypted. Both lists must admit the target; a refusal is a `TARGET_NOT_ALLOWED` connection failure naming the secret. (An OAuth connection's client secret goes to the token endpoint, which `credentialEndpointAllowlist` governs.)
- **A Slack integration's `botToken` is held to `slack.com`.** The channel router checks a vaulted `botToken` against `https://slack.com/api/` before resolving it, for channel integrations and legacy agent channel connectors alike; a token whose list does not name `slack.com` is withheld — the integration cannot post, and a `[SECURITY]` WARN names the secret and the integration. Signing secrets are never sent anywhere and are not checked.
- **Enforced where the reference is resolved for an outbound request**, because that is the only moment the destination is known: an HTTP call (`httpcalls.json` — URL, headers, body and query parameters are all collected and checked against the fully resolved target URL before anything is sent), an LLM provider's configured endpoint (every parameter in `langchain.json` that names one: any key ending in `url` such as `baseUrl` or `serverUrl`, `uri`, `endpoint`, Vertex's `apiEndpoint`, `apiBase`, `api_base`, `host` or `hostname`, compared case-insensitively; for an OpenAI-compatible preset without `baseUrl`, the preset URL its `region` selects), an embedding model's endpoint parameters in a RAG configuration (the same keys; one the provider does not honour is checked first, then refused as unsupported), every host a vector store connects to (pgvector and Qdrant `host:port`, the Elasticsearch `serverUrl`, the Chroma `baseUrl`, each host of a MongoDB Atlas connection string, its `proxyHost` included — checked after the string is decrypted, since it is often the secret itself, and before anything connects; for `mongodb+srv://` that is the SRV name, which is the entry to list: the driver resolves it to replica-set hosts only within that name's parent domain, so the list trusts whoever controls that DNS zone), an MCP server's `url` for a static `apiKey`, and an A2A peer's URL — for a task call, the endpoint the peer's agent card announced, which need not be the configured host. A refusal names the reference, the destination and the list — none of them a secret — and the `PUT …/grant` call that fixes it; the call, the build or the discovery fails (an MCP server is reported as `INVALID_CONFIGURATION`), the key is not sent. A list that cannot be read is treated the same way: a key whose destinations are unknown is not a key that may go anywhere.
- **A restricted secret cannot be a test secret.** An agent test suite hands the value of a `secretContext` reference to the agent under test in plain text, so a secret with a host list is refused there, when the suite is saved, when a run is started and again before a case resolves it — see [Agent testing](agent-testing.md).
- **A secret pinned to hosts travels only as the credential of a header or a query parameter,** unless it also has `sendAsData`: an allowed host could hand it back to the author of the call otherwise. See [Where in an httpcall a secret may go](#where-in-an-httpcall-a-secret-may-go-sendasdata).
- **Absent or empty means any destination.** That is what every secret stored before the field existed has, so adding the field changes nothing for those until an operator sets it. `[]` or `["*"]` on the grant endpoint removes a restriction; an omitted field on a rotation or a grant edit keeps the stored list.
- **Changing the list evicts what was built with the old one.** Models, embedding models and stores and MCP clients are checked when they are built and then cached, so a grant edit that sets `allowedHosts` also invalidates the secret's cache entry, and every cache listening for that rebuilds — re-checking — on next use. A cached chat model whose parameters reach a secret through a `${vars:…}` variable cannot be matched to the secret, so every variable-bearing chat model is evicted along with it.
- **A provider's default endpoint is checked too.** An LLM or embedding configuration with *no* endpoint parameter sends to the provider's own default host — and the editor chooses the provider `type`, so a key restricted to `api.openai.com` could otherwise go to `api.anthropic.com` by switching the type and leaving `baseUrl` out. The default is checked like a configured endpoint: `api.openai.com` (`openai`; `azure-openai` whenever `nonAzureApiKey` is set, which sends there even with an `endpoint`, and without an `endpoint`), `api.anthropic.com`, `generativelanguage.googleapis.com` (`gemini`), `api.mistral.ai`, `router.huggingface.co` (`huggingface`), `huggingface.co` (`jlama`'s model download, which `authToken` authenticates), `bedrock-runtime.<region>.amazonaws.com` (`us-east-1` when no `region`), `<location>-aiplatform.googleapis.com` (`gemini-vertex`), `localhost:11434` (`ollama`); for embeddings also `api.cohere.ai` and Vertex's `us-central1` default. An OpenAI-compatible preset is checked against the URL its `region` selects — also when the configuration carries an `endpoint`-style key the preset does not read. A secret **without** `allowedHosts` is unaffected.
- **Returned in the metadata** (`GET …/{tenantId}/{keyName}`, the list endpoint, the grant response, and a space's secret list) as `allowedHosts`. The Manager's Secrets page shows a restricted secret's hosts under its agent grant and edits them in the **Access** dialog, which sends the list only when it changed (removing every host sends `[]`).
- **Secrets that are still open are named at startup.** Every secret vaulted before the setup wizard started setting `allowedHosts` — and any an admin stored without it — may still be sent anywhere. Nothing narrows them automatically (only you know which host a key belongs to, and a wrong guess breaks a working agent). Instead, when the vault is enabled, `UnrestrictedSecretsCheck` scans the current version of every LLM, MCP-calls, RAG, httpcalls, parser and channel configuration for `${vault:…}` references after boot and logs **one** `[SECURITY]` WARN listing each referenced secret without `allowedHosts` as `tenant/key`, the configurations that use it, and the `PUT …/grant` call above. The list endpoint (`GET /secretstore/secrets/{tenantId}`) carries the same information per entry: `unrestrictedDestination: true` when `allowedHosts` is empty (live), and `referencedBy`, the configurations the last complete scan found (absent until one has finished — also after a scan that could not read every configuration, which says so in a second `[SECURITY]` WARN rather than report a shorter list as complete). The scan does not follow `${vars:…}` or `${connection:…}` indirection and reads current configuration versions only.

### Where in an httpcall a secret may go (`sendAsData`)

`allowedHosts` protects a key from **other hosts**. It does not protect it from the **author of a call** to an allowed host. What an API takes as input it may return in another spelling (every LLM API does: "repeat this with a space between the characters"), store, or forward: a Slack token sent as the `text` of `chat.postMessage` arrives in the author's own channel. The [echo redaction](#secret-references) looks for the exact value and its usual encodings in the response, which helps against none of that. So a secret restricted by `allowedHosts` is sent only where it is unmistakably the **credential** of the request. Anywhere else it is sent as **data**, and that needs `sendAsData: true` on the secret:

| Place | Without `sendAsData` |
| --- | --- |
| A header with a credential name whose value is the reference alone, or one scheme word and the reference (`Bearer ${vault:k}`, `ApiKey ${vault:k}`, `Basic ${vault:k}`) | Sent |
| `Authorization` and `Proxy-Authorization` with a scheme that has parameters: `Token token=${vault:k}`, `PVEAPIToken=user@pam!id=${vault:k}`, `key="${vault:k}", secret="${vault:s}"` | Sent, within the limits below |
| `Cookie`: each reference is the whole value of a `name=value` pair | Sent |
| A query parameter with a credential name whose value is the reference alone (`queryParams`, or after the `?` of `path`) | Sent |
| Any other header (`User-Agent`, `X-Title`, `X-Request-Id`, and also a vendor's own `X-Amp-Id`) | Refused |
| A credential header or parameter with other text around the reference, or a line break or another control character in a header | Refused |
| Any other query parameter (`q`, `text`, `channel`) | Refused |
| The request body; the URL before the `?`, host included | Refused |

**Credential header names** are the ones for which EDDI hides a literal: a name that contains `token`, `secret`, `password`, `credential`, `signature` or `cookie`, one with the word `auth`, `authorization`, `session` or `sig`, and one that ends in `key` (`X-Api-Key`, `Ocp-Apim-Subscription-Key`). In addition names ending in `passphrase`, names with the word `jwt`, and `CF-Access-Client-Id`. Not among them, although the name reads like it: a name with the word `meta`, `forward`, `forwarded` or `property` (the author of the call makes up the rest of such a name), `Idempotency-Key`, cache, surrogate, routing and partition keys, and a session id, name or path. **For a vendor header with an unusual name** an administrator allows the secret as data.

**In `Authorization` and `Proxy-Authorization`** other text may stand around the references when the configuration wrote all of it (no template expression or section in the value; a `${vars:…}` is fine), it is at most 64 characters in total, and each reference is a whole parameter value: after the start, a space, `=`, `:`, `!`, `,` or `"`, and before the end, a space, `,`, `;` or `"`. In the custom headers of a model this form is not available.

Why so little text: a host may echo a value cut to a fixed length, and only the whole secret is recognised and removed from an answer. Text in front of the reference moves the cut into the secret. With a limit of 100 characters and a key of 51, 50 characters of padding leave 50 of the 51 readable.

A credential name for a query parameter is the one for which a [configuration read](#configuration-read-redaction) hides a literal: `key`, `api_key`, `token`, `access_token`, `sig`, `signature`, `subscription-key`, `password` and the like; `appid` counts as well. A name with a `[` or a `.` does not (`metadata[token]`): what stands inside such a container is a name the author makes up.

For **Basic authentication** store the base64 of `user:password` as the secret and write `Basic ${vault:k}`, or use a [`BASIC` connection](connections.md), which builds the header from a user name and a vaulted password.

**The rule applies to secrets restricted by `allowedHosts` only.** One without a host list can already be sent to any host in a header by whoever may use it, so refusing it elsewhere would protect nothing. It starts to apply when you pin the secret to hosts.

**An LLM task is held to the same rule** in `customHeaders` and `customQueryParams`, in the task, a cascade step, the judge model and a model-backed guardrail: each entry is judged as the header or query parameter it is sent as. Under `enforce` a save is a `400` and the model is not built. A parameter that is one reference and nothing else names a secret that holds the whole JSON object, header names included; that is accepted. An agent is still deployed, and the refusal comes with the turn that builds the model.

The same holds for a `${vars:…}` that expands to a vault reference. A refused call fails **before anything is sent**, with an error that names the call, the field, the secret and the call below; a tool call that needs approval is refused before anybody is asked. Saving an httpcalls configuration in which such a reference is certain to be sent as data is a `400` naming the field. Where that depends on a `${vars:…}`, a template expression or a `{#if}`, the save goes through and the call is judged when it runs. A secret that does not exist yet, or one of a [space](#secrets-that-belong-to-a-space) (`${vault:<tenant>/…}`), does not stop a save: that call is refused when it runs.

Some APIs take a credential nowhere else: an OAuth token endpoint that wants `client_secret` in the form body, a webhook URL or a bot API with the token in the path, a vendor header with an unusual name. An administrator allows it per secret, without needing its value:

```bash
# allowedAgents is required on this endpoint and replaces the grant: send the secret's current list
curl -X PUT "$EDDI/secretstore/secrets/default/crm-client-secret/grant" \
  -H 'Content-Type: application/json' \
  -d '{"allowedAgents": ["*"], "sendAsData": true}'
```

`sendAsData` can also be sent when the secret is created. It is `false` unless somebody set it, is returned in the metadata, the listing and the grant response, and is kept by a rotation, a grant edit and a host edit that do not send it; `false` takes it away. Every change is in the audit ledger with the grant. Whoever may write an httpcall with such a secret should be trusted to read it, so narrow its `allowedAgents` and `allowedHosts` too. A [space's secret](#secrets-that-belong-to-a-space) gets it the same way, from an `eddi-admin` under the space's tenant; the space endpoints do not accept it. The setup wizard never sets it: it writes the `apiAuth` it vaults into a header, and refuses an `apiAuthHeader` that is no credential header before it stores anything. In the database the permission is a [keyed tag](#grant-lists-are-tagged), so it cannot be granted there; a tag that no longer verifies (after a lost master key, for example) means "not allowed", and it is set again with the call above.

- **What is left.** The rule goes by names and shapes, so it cannot stop an allowed host from treating a credential as content:
  - a host that echoes request headers or credential-named parameters in another form, cut short, or stores them where the author can read them;
  - a credential-named parameter that the host *forwards*. GitLab's `POST /projects/:id/hooks?url=…&token=…` sends that `token` in plain text to `url`, so a token pinned to `gitlab.com` reaches whoever owns the project the call names;
  - a header that contains a credential word and is content on that host. Known families are left out of the credential names: `Upstash-Forward-<Name>`, which QStash sends on to the destination as `<Name>`, and `Helicone-Property-<Name>`, which Helicone shows in its request table. Another host may have one that EDDI does not know;
  - a cookie of any name.

  Restrict such a secret to agents whose authors may know it, or do not use it with that host.
- **Pinning a secret later can cut off a call.** When a `PUT …/grant` gives an unrestricted secret its first `allowedHosts`, every httpcall and model that sends it as data is refused from then on. The response names the stored ones (`configurationsSendingAsData`, at most 100; `configurationsSendingAsDataComplete: false` when the list was cut or something could not be read), also with `?dryRun=true`. Send `sendAsData: true` in the same request to keep them working. Setting `allowedHosts` by storing the secret again (`PUT /{tenantId}/{keyName}`), or through a space, does not list them; the next start does.
- **Values a user typed in the conversation** (`scope: secret`, [auto-vaulted](#secret-input-agent-conversations)) have no `allowedHosts`, so a login call can post them.
- **`eddi.vault.data-placement`** decides what a violation costs: `enforce` (the default), `warn` (the call is sent and logged once per call) or `off`. An unrecognised value fails startup.
- **At startup**, unless the rule is `off`, one `[SECURITY]` WARN names every stored httpcalls and LLM configuration whose requests are refused, or would be under `enforce`. Like the grant response, it reads the current version of each configuration and the versions that deployed agents pin, with `${vars:…}` expanded and every branch of a template taken as sent. A credential header or parameter with `{#…}` sections is judged for each branch by itself. Two sections side by side are not judged together, nor is a reference written inside an expression (`{a ?: '${vault:k}'}`), so a call refused for that alone is not named. Not read: the models of an agent's dream, a group, a knowledge base or a channel; an agent deployed on another node with `autoDeploy=false`, and a version that only a [group's approved-result action](group-approved-result-actions.md) pins.

### Grant lists are tagged

`allowedAgents` and `allowedHosts` both read "no limit" when they are empty, and they
are ordinary columns that a grant edit rewrites without touching the value. So each
list is stored with a keyed tag (HMAC-SHA256 under a key only a node with the master
key can derive, over the tenant, the key name and the list). A list that changes
without its tag — directly in the database, or by restoring another copy of the
secrets — is noticed, and **the secret is not handed out** until an administrator has
looked at the grant and confirmed it. Value rotations, DEK rotations and KEK rotations
leave the tags valid.

- **What you see.** `GET /secretstore/secrets/{tenantId}` marks the secret
  `grantUnverified: true`, the Manager's Secrets page shows "Access needs review" on
  its row, and the startup log names every such secret in one `[SECURITY]` line. An
  agent that uses it fails as it does for a secret that cannot be read.
- **How to settle it.** Check the allowed agents and hosts shown. If they are right,
  confirm them: the **Confirm as shown** button on the row, or
  `POST /secretstore/secrets/{tenantId}/{keyName}/grant/accept` with the two lists you
  looked at as the body (`{"allowedAgents": […], "allowedHosts": […]}`). The grant is
  confirmed only if those are still the stored lists; if they changed meanwhile the
  answer is `409` with the lists as they are now and nothing is confirmed. If the lists
  are not right, change them with `PUT …/grant` as usual. Send `expectedAllowedHosts`
  (the host list you loaded) with `allowedHosts` and the hosts are written only if the
  stored list is still that one (`409` with the current list otherwise), as
  `expectedAllowedAgents` does for the agents. A save confirms **the lists
  it carries and no other**: a request that sends only `allowedAgents` leaves a changed
  `allowedHosts` awaiting confirmation, and the answer says so (`grantUnverified` and a
  note naming the call). The Manager's access dialog shows both lists and sends both
  for such a secret, so one save there settles it. After restoring the secrets from
  another copy, `POST /secretstore/secrets/admin/accept-stored-grants` confirms every
  secret in one call and returns, under `accepted`, each secret it confirmed with the
  two lists exactly as it confirmed them (taken when the confirmation was written, so
  a list changed a moment later does not show up there; such a secret is marked for
  review again), and separately the secrets it could not confirm because a list
  changed while it ran or holds an entry that is not text (`unresolved`): those are
  still not handed out and need confirming, or their lists replacing, one by one. Each secret is confirmed on its own. If the call fails
  part-way it answers `500` and still lists under `accepted` what it had confirmed
  by then; repeat it for the rest. A repeat lists only what it confirms itself, so
  keep the first answer: it is the only one that names those secrets. If an answer
  is lost altogether (the connection dropped), the server log has one `[SECURITY]`
  line per confirmed secret with both lists, and `GET /secretstore/secrets/{tenantId}`
  shows every grant as it now stands. A confirmation is one decision on both lists: either the
  stored pair is the pair that was reviewed and both are confirmed, or neither is.
- **Who confirmed what.** Every confirmed secret is written to the log (`[SECURITY]`,
  with the account and the call) and to the audit ledger (`taskType: vault`,
  `taskId: vault.grant.confirm`): the actor, the secret, the two lists as confirmed, and
  where it came from (`grant/accept`, `accept-stored-grants` or `adopt-master-key`).
  An edit through `PUT …/grant` is written there too (`taskId: vault.grant.update`), with
  the actor and both lists before and after: names only, never a value. So is storing an
  existing secret again with lists, here (`origin: rest`) or for a space
  (`origin: space`). The lists come from the write itself: what it replaced and what it
  stored, whoever else edits the secret at that moment. An edit of both lists is two
  writes and leaves two entries. If a write fails and nobody can tell whether it was
  stored, the entry says `result: "attempted, outcome unknown"` with the lists that were
  asked for (`requestedAllowedAgents`, `requestedAllowedHosts`); compare it with the
  secret's lists. An edit that was refused leaves no entry. Every server is told to drop its
  cached copies before the entry is written, so a slow ledger delays no revocation.
  The ledger is best effort here, as it is for every other administrative action: a change
  that is stored is not undone or answered with an error because the ledger did not take
  its entry (its queue is full, for example). The server log then has the entry as JSON in a
  `[SECURITY]` line (each list is cut after 16384 characters, which a field `…Cut` beside it says), `eddi_vault_grant_audit_lost_total` counts it (attempts with an unknown outcome
  included), and the answer to a stored change carries
  a `warning` (for a space secret in the `X-Eddi-Warnings` header).
- **Confirming needs the current key.** A server that was not restarted after the vault's
  key was replaced (an adoption, a master key rotation) answers a confirm call with `409`
  and asks for its restart, because the other servers would refuse what it confirms.
- **A list with an entry that is not text** (`null` or a number, from old data or another
  tool) cannot be verified or confirmed. That secret alone is refused, also inside the
  upgrade period, and marked `grantUnverified`; the listing and every other secret are not
  affected. The confirm call answers `409` (`conflict: grantMalformed`), and
  `accept-stored-grants` returns it under `unresolved`. Replace the lists with
  `PUT …/grant`; the listing shows such an entry as `null`. For a `null` entry a save in
  the Manager's access dialog does it. A number, or a value that is not a list at all, is
  shown as `null` too but does not match it, so there send the `PUT` without
  `expectedAllowedAgents` and `expectedAllowedHosts`. An agent list that contains
  `*` means every agent whatever else it holds, and is not affected.
- **A record with another field that is not text** (its encrypted value, initialisation
  vector, tag, …) is refused alone as well, whatever `eddi.vault.grant-binding` says, and
  is listed and marked like the others. There is nothing in it to confirm: store the secret
  again with its value, description, allowed agents and allowed hosts. A MongoDB document
  whose key name is not text is listed as `(unreadable name, _id …)` and can only be
  removed in the database.
- **If the tag key itself is unusable** (the vault metadata value `vault-checksum-key`
  is stored but damaged, or does not open with the node's master key; or there is none and
  the master key check `vault-kek-check` does not open), nothing can be
  verified. Every secret is refused then, with or without a tag, in `auto` and `enforce`
  alike. A metadata entry that exists but holds no text counts as damaged, never as
  missing. The log says so once with `[SECURITY]`, the listing still works and marks the
  secrets, and the confirm calls answer `409` with what to do:
  - a node on the wrong master key: restart it with the right one;
  - a KEK rotation that did not finish: run `rotate-kek` again with the same two keys;
  - otherwise `POST /secretstore/secrets/admin/adopt-master-key?confirm=true` replaces
    the key, tags every grant as it is stored and returns those grants for review. Then
    restart every other server (see [Lost master key](#lost-master-key)). If the answer
    says `grantsNeedConfirmation: true`, confirm the grants with `accept-stored-grants` as well.
    A damaged record of the upgrade period (`vault-grant-binding`) does not stop the
    adoption: a sound one replaces it.
- **While the database does not answer**, no secret can be read from it, whatever its tag. The
  check itself goes on with the tag key a server has already loaded, so the failure leaves no
  verified grant refused or marked for review. A server that could not load the key yet refuses
  every secret with "try again". Nothing has to be repaired: it ends by itself as soon as the
  database answers.
- **A store that by its type keeps no vault metadata** never has a key. MongoDB and
  PostgreSQL both keep it, so this concerns custom stores only: a row without a tag is handed
  out unchecked, which the log says once as a warning, and a row that carries a tag is
  refused; under `enforce` everything is. The same warning is logged once with `off`.
- **Upgrading.** Nothing to run. The first node that starts with this check records
  when it did, and for `eddi.vault.binding-settle-period` (24 hours by default, set it
  longer if a rolling upgrade takes longer) a list that has no valid tag yet is
  accepted, tagged and logged (if the tag cannot be written just then, the secret is still
  handed out and tagged at a later read) — that covers every existing secret and every grant
  edit a node of the previous version still makes while the cluster is mixed. Every
  start also tags what is left, so secrets nobody uses are tagged too.
  The end of the period does not refuse anything by itself. When it ends, **one last
  pass** runs over every secret (on one node of a cluster; a node that starts after
  the deadline runs it at its start) and tags what an older node still edited late in
  the period, including secrets nobody has read since. When that pass has finished it
  records so, and from that record on a list without a valid tag is refused. A pass
  that could not finish (the database was unreachable, a list changed under it) records
  nothing and is repeated; until it has finished, such a list keeps being accepted, except
  while the record of the last pass cannot be read: then it is refused until it can.
  The pass is owed for one more period at most: a deployment that reaches twice the
  period without it (it was switched off the whole time) refuses from then on, and
  the secrets concerned need confirming.
  If you roll back to the previous version, edit grants there, and upgrade again
  after the last pass, those secrets need confirming.
- **`eddi.vault.grant-binding`**: `auto` (default, as described), `enforce` (checked,
  and no upgrade window is ever opened), `off` (tags are written, nothing is checked).
  It is read at startup; blank means `auto`, and with any other value EDDI does not
  start, as for `eddi.vault.grant-enforcement`.
  The record of when the window opened lives in the same database as the secrets.
  Removing it while any secret carries a tag does not open a new window, with or
  without the tag key (that is refused and logged). Neither does a record that is there
  and cannot be read, nor one that disappears while a server that has read it is running.
  But somebody who can write the
  database could remove the record *and* every tag, which looks to the next server that
  starts like a deployment that has not been upgraded. A window opened on a vault that
  already holds secrets is therefore logged as a `[SECURITY]` warning with their number:
  expect it once, at the first start of this version. The record of the last pass lives there too: taking it
  away, or putting an earlier copy of the vault metadata back, makes the pass look
  owed again, but only until twice the period has passed since the window opened,
  because that instant comes from the signed record and cannot be moved. `enforce`
  closes both: it never waits for a window or a pass. Set it once the upgrade has
  settled.
  To put a database back to a copy from before the upgrade, stop every EDDI server first;
  the next start then tags the secrets as at the first upgrade. If a server was running
  meanwhile and refuses them, review them and confirm them with `accept-stored-grants`.
- **What a tag does not show.** That a list is the newest one. An older list put back
  together with its own older tag still verifies.

### Required on a create

`allowedAgents` limits which agents may reference a secret, but any editor can write a configuration that sends a referenced secret to a URL of their choosing, so a secret created without `allowedHosts` went wherever the next configuration edit pointed it (security review 2026-10-17, H1). Under `eddi.vault.grant-enforcement=enforce` a **create** — through `PUT /secretstore/secrets/{tenantId}/{keyName}` or a space's `PUT /spacestore/secrets/{key}` — therefore has to say where the secret may go, the same way it already has to say which agents may use it:

| `allowedHosts` on a create | Result under `enforce` |
| --- | --- |
| omitted | **400**, naming the field and the `["*"]` opt-out |
| `[]` | **400** — every layer reads an empty list as "any host", so a list filtered down to nothing must not create an open secret |
| `["*"]` | stored with no destination restriction, said out loud. `"*"` is only accepted alone; it is never a pattern |
| `["api.openai.com", …]` | stored as given, validated as above |

Under `warn` and `off` an omitted list still creates an unrestricted secret. A **rotation** may omit the list in every mode and keeps the stored one. The setup wizard derives the list itself ([Where a wizard key may be sent](#where-a-wizard-key-may-be-sent)), and the Manager's **Add Secret** dialog, its inline create in the secret picker and the Workspaces page ask for it, offering *Any host* as the explicit choice.

## Encryption

### Envelope Encryption

EDDI uses **envelope encryption** — each tenant gets its own random Data Encryption Key (DEK), which is itself encrypted by a Key Encryption Key (KEK) derived from the master password.

```text
Master Password → PBKDF2 (600,000 iterations) → KEK
                                                  │
Secret → tenant DEK → AES-256-GCM encrypt → ciphertext
                │
                └→ KEK wraps DEK → encrypted DEK
                        │
                        └→ stored: { encryptedDek, iv, ciphertext, dekId }
```

`dekId` is `<tenantId>#g<generation>` — readable on purpose, so `default#g3` in a
database row tells an operator exactly what it means. A tenant holds one DEK row per
generation because [rotation adds one rather than replacing the key](#dek-rotation-is-additive--it-adds-a-generation),
and ciphertext therefore has to say which key sealed it. A value written before
generations existed carries no generation and reads as generation 1.

**Ciphertexts are bound to their rows.** A secret is sealed with AES-GCM associated
data `tenantId|keyName|dekId`, so a ciphertext copied into another row by someone
with write access to the database fails authentication instead of decrypting as that
row's value. Rows written before this keep decrypting through a no-AAD fallback, so
nothing has to be migrated, and the fallback retires itself: the first time such a row
is resolved it is re-sealed in the bound form in place (same value, same DEK
generation, not counted as a rotation), guarded on the IV it was read with so a
concurrent store or DEK rotation always wins, and logged once per key. The same write
replaces a legacy bare SHA-256 checksum with the keyed form. A DEK rotation
still re-seals every remaining row, including those never read. System values (such as the pinned audit key) are bound to their name and have
no unbound form. Wrapped DEKs are not bound.

**Sealed runtime data is bound too.** OAuth connection grants are sealed through the
generic `seal()` API, which used to bind nothing: one user's refresh token copied
into another user's grant row — or an access token copied into the refresh-token
field — opened there. The API now takes a *context* naming the row and the field
(`ISecretProvider.seal(tenantId, plaintext, context)`), and the AAD is
`eddi-sealed-data|v1|tenantId|dekId|<UTF-8 byte length>:context`, a prefix distinct from a
secret's and a system value's so no sealed value of one kind passes as another. A
grant's context is its connection name, its principal and `access`/`refresh`.

*Migration — nothing to run.* Grants sealed before this keep opening: the bound
form is tried first and the unbound one only if it fails, exactly as for secrets.
Every grant **written** from this release on (a new link, every token refresh) is
bound. **Every start** re-seals what is left, in the background and on the generation
each value is on: named secrets nobody has read yet, and every OAuth grant still
holding an unbound token. A `POST /{tenantId}/rotate-dek` does the same.

*The fallback retires itself.* A start that finds nothing unbound left records that in
the vault's metadata (signed, so it cannot be moved in time). For
`eddi.vault.binding-settle-period` (24 hours by default) from then, an unbound value
that still shows up is accepted, because a node of an older version may still be
writing. When the period ends, **one last pass** runs (the same one as for the grant
tags) and re-seals what such a node wrote late, including values nobody has read
since. Once that pass has found nothing unbound left it records so, and from that
record on an unbound value is no longer opened: it fails like any other ciphertext
that does not authenticate. A last pass that could not finish, or still found a value
it could not re-seal, records nothing and is repeated a few times and at every start;
until it has finished, unbound values keep opening. The startup log says when the
last pass is due. Reading an unbound value never changes these records.

`eddi.vault.accept-unbound-legacy-data` is **unset** by default, which means "follow
that record". An explicit value wins:

- `true` always opens unbound values, and keeps re-sealing them. This is how a copy
  restored from before the binding is brought back: set it, restart (the start
  re-seals everything), remove it again.
- `false` never opens them, whatever the database says. The record lives in the same
  database as the data, so somebody who can write the database can remove it and
  unbound values are accepted again until a clean start and the last pass a period after it; `false` is the one
  state that cannot be undone from the database. Set it once the startup log has
  reported that every sealed value is bound.

A read or a DEK rotation that needed the unbound form, secret or sealed data, is counted
in `eddi_vault_legacy_unbound_opened_count_total` (Micrometer name
`eddi.vault.legacy.unbound.opened.count`), refused ones included. The pass at each
start is not counted there: it reports what it re-sealed, and what it could not confirm
as bound, in the startup log. A row the database did not deliver or did not store counts
as not confirmed, so an interrupted pass never starts the countdown. A named secret that
the current keys cannot open at all does not count: no pass can re-seal it, and reading
it fails in either form.

**One generation per row.** A grant stores both tokens under a single `dekId`. They
are now sealed in one call (`sealAll`), against one active-DEK lookup. Sealed one
at a time, a rotation committing between the two calls could leave the refresh
token under a generation the row did not name — and that grant could never refresh
again.

**The per-deployment salt is created once, by whichever replica gets there first.**
It is written with an insert-if-absent and every other replica adopts the winner, so
two replicas booting against an empty database cannot each derive their KEK from a
different salt. A salt that cannot be read fails the start: falling back to the
legacy salt on a deployment that has a random one derives the wrong KEK.

**An upgrade that stays on the legacy salt is told so, louder each time.** A deployment
that already holds DEKs but no per-deployment salt — one upgraded from before 6.0.2 —
boots on the legacy fixed salt so its DEKs stay readable, and logs a **WARN** naming
`POST /secretstore/secrets/admin/rotate-kek` as the way out. That salt is shared by every
such deployment, so the master key is then the only secret protecting the DEKs. The first
such boot is recorded (`vault-kek-legacy-salt-seen` in the vault metadata); every later boot
still on the legacy salt logs an **ERROR** instead, with the date the legacy salt was first
adopted and the same command. Rotating the KEK — with the current master key as both old
and new key is enough — generates the per-deployment salt and clears the record.

### Configuration

The vault requires a master key (KEK) to encrypt/decrypt secrets. If not set, the vault is **disabled** — all `${vault:...}` references pass through unresolved and a prominent warning is logged at startup.

#### Installer (Recommended)

The `install.sh` / `install.ps1` installer automatically generates a unique, cryptographically random vault master key during setup and stores it in `~/.eddi/.env`. No manual configuration is needed — the vault is **secure by default** for all installer-based deployments.

The installer offers two options during the "Security" wizard step:

1. **Auto-generate** (recommended) — creates a strong 32-character base64 key via `openssl rand`
2. **Custom passphrase** — enter your own passphrase (minimum 16 characters)

You can also provide the key of a **new** installation in the environment, which keeps it out of
the process list and the shell history:

```bash
# Bash (type the key, it is not shown)
read -rs EDDI_VAULT_KEY && export EDDI_VAULT_KEY
bash install.sh --defaults; unset EDDI_VAULT_KEY
```

```powershell
# PowerShell
$env:EDDI_VAULT_KEY = [Net.NetworkCredential]::new('', (Read-Host 'Vault key' -AsSecureString)).Password
.\install.ps1 -Defaults
```

An installation that already has a key keeps it, and the installer says that `EDDI_VAULT_KEY` was
ignored. `--vault-key=<key>` and `-VaultKey <key>` still work and also replace a stored key; other
users of the machine can see them in the process list while the installer runs.

##### Vault passphrase characters

Use at least 16 characters, and any character except `$` and `\`. The installer stores the key in
double quotes in `.env`, where Docker Compose replaces `$name` and processes backslashes, so
`Correct$Horse-Battery` would become `Correct-Battery`. The prompt refuses the two characters.

A key that contains them and is **already in use** keeps working: the installer stores
it exactly as before and warns, because writing it differently would be a different key and make
the stored secrets unreadable. To move to a stronger key:

1. Read the key EDDI really uses: `docker compose --env-file .env -f docker-compose.yml config`
   in the install folder shows it as `EDDI_VAULT_MASTER_KEY` (a `$$` there stands for one `$`).
2. Rotate to a new key without `$` and `\` ([KEK rotation](#kek-rotation)), with the value from
   step 1 as the old key.
3. Write the new key into `.env` and restart with `eddi restart`.

Moving an existing vault to another machine works the same way as before: pass the same
passphrase, in `EDDI_VAULT_KEY` or with `--vault-key` / `-VaultKey`. The prompt is for new
passphrases only.

**Master key requirements.** In production, startup is refused for a master key shorter than 16 characters, with too few distinct characters, or equal to a known demo value, unless `eddi.vault.allow-weak-master-key=true` is set. Dev and test profiles are not held to this, which is why a short `%dev.` passphrase boots.

Re-running the installer preserves your existing key — it reads from `~/.eddi/.env` and never overwrites it.

#### Manual Configuration

For manual Docker Compose deployments or local development, set the master key using **one** of these methods (in priority order):

```bash
# 1. System property (highest priority)
./mvnw compile quarkus:dev -Deddi.vault.master-key=your-strong-passphrase

# 2. Environment variable (recommended for production)
export EDDI_VAULT_MASTER_KEY=your-strong-passphrase

# 3. .env file in project root (recommended for local dev — add to .gitignore!)
echo "EDDI_VAULT_MASTER_KEY=your-strong-passphrase" > .env

# 4. application.properties (dev profile only — safe to commit)
%dev.eddi.vault.master-key=dev-passphrase
```

Additional vault settings in `application.properties`:

```properties
# Cache for resolved secrets (avoids repeated decryption)
eddi.vault.cache-ttl-minutes=5
eddi.vault.cache-max-size=1000

# Whether an agent referencing a secret it is not granted may deploy:
# off | warn | enforce (default). See "Agent Grants" above.
eddi.vault.grant-enforcement=enforce

# Whether an httpcall may send a secret restricted to hosts as data (body, path, a header or
# query parameter that is not a credential) when the secret does not allow it (sendAsData): off | warn | enforce (default).
# See "Where in an httpcall a secret may go" above.
eddi.vault.data-placement=enforce

# Whether agent setup reuses a vault entry that already holds the same
# plaintext key: checksum (default) | never.
# See "Reusing one key across agents" below.
eddi.setup.vault-key-reuse=checksum
```

> **⚠️ Important:** The vault master key encrypts all stored API keys. If the master key is lost, all encrypted secrets become **permanently unrecoverable**. Back up your `~/.eddi/.env` file. If the key has already changed and the old one is unavailable, follow [Lost master key](#lost-master-key): adopt the new key with `POST /secretstore/secrets/admin/adopt-master-key?confirm=true`, then `POST /secretstore/secrets/{tenantId}/reset?confirm=true` clears each tenant's unrecoverable entries so it can start fresh.

## Secret Input (Agent Conversations)

Agents can request secret input from users (e.g., API keys during setup). The flow works end-to-end across backend, chat UI, and Manager.

### Backend: PropertySetterTask + Conversation Scrubbing

When a property has `scope: secret`:

1. **`SecretPropertyVault`** (used by `PropertySetterTask` and by the httpcall / MCP / LLM property instructions) detects `scope == secret`
2. The raw value is immediately stored in the vault via `ISecretProvider.store()`, in a slot of its own (`<agentId>.u<userHash>.<nonce>.<name>`)
3. A vault reference (`${vault:...}`) replaces the plaintext in memory
4. The raw `input:initial` entry, and any other copy in the conversation step, is scrubbed

When the **client flags input as secret** (via the `secretInput` context key):

1. `Conversation.isSecretInputFlagged()` checks for `{"secretInput": {"type": "string", "value": "true"}}` in the context map
2. `storeUserInputInMemory()` replaces the display value with `<secret input>` in conversation output
3. The actual plaintext still flows through lifecycle data for the whole turn, so tasks — the parser, `PropertySetterTask` — can use or vault it
4. When the turn ends (completed, stopped, paused or failed), `Conversation.scrubSecretClientInput()`:
   - replaces `input:initial` and `input:normalized` with `<secret input>`;
   - clears the parsed expressions and intents derived from the input;
   - re-asserts `<secret input>` as the displayed `input` (the parser overwrites it with the normalized text mid-turn);
   - removes the raw and normalized text from every other datum and output of the step, and from the pending tool-call batch of a tool-call pause — the transcript the model saw, the gated call's arguments and the redacted arguments an approver is shown. A form of 4+ characters is removed wherever it occurs; a shorter one (a 3-digit PIN) only where it stands as a **whole token** — no letter or digit directly before or after it — so "PIN 739 saved" loses the PIN while "order 17391" keeps its digits. The whole-token pass changes values only, **never map keys**: a short secret is often also a field name (`id`, `to`), and renaming it would corrupt the turn's stored API responses and output items.

   This runs in the turn's `finally`, before the audit flush. The audit ledger records the placeholder as the user input and redacts both forms (4+ characters) from every entry of the turn.
5. So, for turns run on this version, the stored step, the pending approval, API responses, the streamed `done` frame and the audit ledger show `<secret input>`. Clients can rely on the turn output's `input` being the **masked display copy**.
6. **Turns stored before this version** still hold the raw `input:initial` and the parser's normalized copy in the database. They are masked **on read**: every secret turn carries `context.secretInput == "true"`, and conversation reads (REST, MCP, the `done` frame) replace `input`, `input:initial`, `input:normalized` and `expressions:parsed` for such a turn, clear its other parser results, and remove the raw and normalized text (4+ characters) from every other step result and output value they return for it — an output item that echoed the input included. A `returnDetailed` read additionally drops internal keys (`audit:*`, `*:trace:*`, `*Error`), runs every value through the secret redaction filter and masks everything under a credential-named key (`apiKey`, `token`, `secret`, `password`, `authorization`), for every turn, secret or not. Conversation properties are not masked as part of a secret turn (see **Not scrubbed** below); in a `returnDetailed` read only that credential-name masking applies to them. The stored document itself is not rewritten, and the audit entries of those old turns are unchanged.

**Why four characters.** Where a form *is* the input (`input:initial`, `input:normalized`, the displayed `input`) it is replaced whatever its length. Elsewhere it has to be found by searching. From four characters every occurrence is replaced — inside longer words too, and in map keys as well as values of the turn. A 4-digit PIN or a short password is what a password field carries, so the substring search starts there; below that, replacing every "ok" or "7" inside other words and numbers would shred the turn's reply and rename the fields of its stored API responses and output items. A shorter form is therefore searched for only as a whole token and only in values, which removes a PIN echoed into the reply without touching "17391" or a field named `id`. The audit ledger and the read-time masking of older turns use the 4-character substring search only. Secret *context* values keep their own 8-character floor ([Secret Context Values](passing-context-information.md#secret-context-values)).

**Not scrubbed:** a conversation property the agent designer captured the input into (`{memory.current.input}`, the wizard pattern), and its `properties:*` step mirror — neither at turn end nor on read. Keeping it is the designer's explicit choice; give the property the `secret` scope to have it vaulted instead.

**HITL resume sees the placeholder.** Everything after a pause of a secret turn — a RULE pause (`PAUSE_CONVERSATION`) or a tool-call pause — runs after the scrub. A tool approved on resume executes with `<secret input>` where the secret was, and a property setter that runs after the resume reads `<secret input>` from `{memory.current.input}`. `PropertySetterTask` does not store or vault that placeholder: it logs a warning and leaves the property unset. Capture a secret input **before** any rule that pauses the turn.

**A resume cannot search for the secret.** The resume is a later request, and the plaintext is not kept past the pause — not in the conversation document, not in the resume bookmark, not as a hash (a hash of a PIN or short password stored beside the conversation is reversed offline in seconds, and a hash cannot be searched for inside a longer text anyway). The resumed turn's audit entries record the placeholder as the input, because the step was scrubbed at the pause. What a resumed task *reintroduces* is not redacted — from the ledger or from the stored step: a value copied out of a conversation property that captured the input (the designer's choice above), or a tool or API result that happens to contain it. Give a property that must never reappear the `secret` scope.

When the **client sends a credential as context** — for example the caller's token for a
downstream API — it marks that context entry `"secret": true`. The value works for that one
turn and is replaced by `<secret context>` in everything that outlives it. See
[Passing Context Information → Secret Context Values](passing-context-information.md#secret-context-values).

### Output InputField Directive

To signal the chat UI to show a password field, use the `inputField` output type in your output configuration:

```json
{
  "type": "inputField",
  "subType": "password",
  "label": "API Key",
  "placeholder": "Paste your API key here"
}
```

The explanatory sentence ("Please enter your API key:") belongs in a sibling `text` output item in the same action's output set — the `inputField` item only controls how the input is rendered.

### Chat UI: Password Fields + Secret Mode

Both the **Chat UI** (`ui/chat`) and the **Manager chat panel** (`ui/manager`) support secret input:

**Backend-driven password fields:**

- When the backend response contains an `inputField` output item with `subType: "password"`, the chat UI replaces the normal text input with a masked `<input type="password">` field
- An **eye toggle** button allows the user to reveal/hide the value
- After submission, the input reverts to the normal text field

**Proactive secret mode (client-initiated):**

- A 🔒/🔓 toggle button on the chat input lets users mark any input as secret
- When toggled ON, the input becomes a password field with eye toggle
- The `secretInput` context flag is sent to the backend, triggering output scrubbing in `Conversation.java`

**Security measures:**

- Chat UI state for secret values is **ephemeral** — cleared on submit or dialog close
- No secret values are stored in browser `localStorage` or `sessionStorage`
- `autoComplete="new-password"` prevents browser caching

### Example: collecting a key in a conversation

An agent that asks the user for an API key mid-conversation wires it up like this:

```json
// Output configuration — prompts with a password field
// (pair it with a sibling `text` item that explains what to enter)
{
  "type": "inputField",
  "subType": "password",
  "label": "API Key",
  "placeholder": "Paste your API key here"
}

// Property setter — auto-vaults the input
{
  "name": "apiKey",
  "valueString": "{memory.current.input}",
  "scope": "secret"
}
```

The `scope: secret` instruction causes `PropertySetterTask` to store the API key in the vault and replace the memory value with a `${vault:...}` reference.

## Auto-Vaulting (Agent Setup)

When creating agents through the Manager's agent wizard, the Platform Operator, or the Setup API directly (`POST /administration/agents/setup` and `/setup-api`), API keys are **automatically stored in the vault**. You don't need to manually create vault entries.

### How It Works

1. User provides an API key during agent setup
2. `AgentSetupService.vaultApiKey()` resolves it against the vault (see *Reusing one key across agents* below)
3. A vault reference (`${vault:setup.<agent-name>.<timestamp>-<random>.apiKey}`, or the name you chose) is written to the LLM configuration
4. When the vault is enabled, the plaintext key is never persisted in MongoDB — only the vault reference is stored
5. The entry is stored with an [`allowedHosts`](#destination-allow-list-allowedhosts) list — see *Where a wizard key may be sent* below

### Where a wizard key may be sent

Every editor can read the LLM configuration that holds the reference, so a key stored with no destination list could be copied into a configuration pointed at an editor's own host and received there on the first turn (security review 2026-10-17, H1). Every secret the setup wizard **creates** — the LLM `apiKey`, and on `/setup-api` the `apiAuth` it vaults — is therefore stored with the destinations it was meant for:

| Request | `allowedHosts` stored |
| --- | --- |
| a base URL (`baseUrl` on `/setup`, `llmBaseUrl` on `/setup-api`) | that URL's host, with its port when the URL spells one |
| no base URL, a provider with a known endpoint | the provider's host: `api.openai.com`, `api.anthropic.com`, `generativelanguage.googleapis.com`, `api.mistral.ai`, `router.huggingface.co`, `huggingface.co` (jlama's model-download token), or the default and regional hosts of a named OpenAI-compatible provider |
| `apiAuth` on `/setup-api` | the host of each generated httpcall's `targetServerUrl` (from `apiBaseUrl` or the spec's `servers`). A reference alone, optionally after a scheme — `${vault:…}`, `${connection:…}`, `${vars:…}`, `${caller:…}` or `${context:…}` (the user's own token, sent per turn as secret context; see [httpcalls](httpcalls.md#per-turn-credentials-from-secret-context)) — is written as given and nothing is vaulted |
| `"allowedHosts": ["api.example.com", "proxy.example:8443"]` | exactly that list, for every secret the request vaults — validated as on the secrets API |
| `"allowedHosts": ["*"]` | no list: the secret may go anywhere |

Under `eddi.vault.grant-enforcement=enforce` (the default) a secret is never stored open by accident: when the request names no endpoint and the provider has none setup knows (`azure-openai` without an endpoint, for one), the setup is refused with a **400** before anything is written, and the message says to pass the endpoint, a host list, or `["*"]`. Under `warn` and `off` the secret is stored open and a `[SECURITY]` warning is logged. A configuration that names no endpoint uses the provider's own default, which is checked against the list like a configured endpoint (see [A provider's default endpoint is checked too](#destination-allow-list-allowedhosts)), so the default hosts above are also what the agent needs in order to work.

Plaintext reuse (below) follows the same rule: an existing entry holding the same key is reused only when it is restricted to the same hosts — an `["*"]` request reuses only an open entry — and not marked `sendAsData`, so a key vaulted open by an earlier release is not handed to new agents; a restricted copy is stored instead. An entry named in `vaultKeyName` that already exists, or a `${vault:…}` reference passed as `apiKey`, is used as it is: that entry is the administrator's own, restricted however they left it. Narrow an older open entry with `PUT /secretstore/secrets/{tenant}/{key}/grant {"allowedAgents": ["*"], "allowedHosts": [...]}`.

The list keeps the key from other hosts. It does not keep an editor from sending the key to the provider itself as part of a prompt. That is refused by [the rule on where a secret may go](#where-in-an-httpcall-a-secret-may-go-sendasdata), because a wizard key does not get `sendAsData`; what that rule leaves open is stated there.

`allowedHosts` is an administrator's field like `grantReferencedSecrets`, and is not exposed on the MCP `setup_agent` / `create_api_agent` tools; those always derive the list.

### Reusing one key across agents

One provider key usually serves many agents, so setup avoids storing it many times. Three ways to say "use this key", in the order setup considers them:

| What you pass | What setup does |
| ------------- | --------------- |
| `vaultKeyName: "openai-prod"` (with or without `apiKey`) | Uses that entry. With `apiKey` it **creates** the entry under exactly that name; without one, the entry must already exist. Never overwrites an entry holding a different value — the request is rejected instead, because other agents may already point at it. Accepts the `${vault:openai-prod}` form too. |
| `apiKey: "${vault:openai-prod}"` | Used as-is, never re-vaulted. Surrounding whitespace is trimmed first, so a pasted reference still counts as one. If the key does not exist the setup still succeeds (you may vault it afterwards) but a warning is logged — the agent cannot resolve its credential until it does. |
| `apiKey: "sk-…"` (plaintext) | Reused if the vault already holds that exact value, otherwise stored under a generated name. |

Plaintext reuse is matched on the keyed checksum the vault stores per entry — nothing is decrypted to make the decision, and the match is performed by the vault provider (which holds the checksum key) rather than by recomputing a digest in the setup code — and only entries with `allowedAgents` unset or `["*"]` are candidates, since referencing a narrowed grant from a new agent produces a config that [grant enforcement](#agent-grants-allowedagents) rejects at deploy time. When several entries match, the oldest wins, so repeated setups converge on one entry rather than depending on listing order.

Set `eddi.setup.vault-key-reuse=never` to switch plaintext reuse off and give every agent its own entry again — appropriate when two agents hold the same-valued key today but must be able to rotate independently. Neither setting affects the first two rows above: those are explicit caller decisions. Any other value fails startup, as `eddi.vault.grant-enforcement` does — a typo must not silently switch de-duplication off.

Every setup response carries **`apiKeyVaultReference`** — the reference the created agent's LLM config actually points at, whether this call vaulted the key or reused an entry that already held it. Pass it straight back as `vaultKeyName` (or as `apiKey`) on the next setup to put another agent on the same credential.

It is `null` in two cases: the provider needs no key at all (`ollama`, `jlama`, `bedrock`, `oracle-genai`, …), and the vault is disabled so the key was stored in plaintext — a plaintext key is a secret and is never echoed back in a response body.

A setup can also return **`resources.vaultWarning`**: the chosen key does not exist, or it is granted only to other agents. Neither fails the setup — see *Reusing one key across agents* above — but both end in an agent that was created and cannot use its credential, so both are reported rather than only logged.

`vaultKeyName` accepts three shapes:

| Shape | Parsed as |
| --- | --- |
| `openai-prod` | key `openai-prod` in the `default` tenant |
| `${vault:openai-prod}` | the same — the wrapper is unwrapped, not stored |
| `${vault:acme/openai-prod}` | key `openai-prod` in tenant `acme` |

The **tenant and key components** must each match `[a-zA-Z0-9._-]{1,128}` — the same charset the secrets REST API enforces on create. (The `${vault:…}` wrapper itself is of course not expected to match; it is stripped first.) The constraint is not cosmetic: the components are re-embedded into `${vault:<tenant>/<key>}`, where a `/` inside a *bare* name would re-parse as a tenant separator and a `}` would truncate the reference, leaving the agent pointing at a different secret or none.

Naming one key in `vaultKeyName` and a *different* one in `apiKey` is rejected rather than silently resolved in favour of either.

`vaultKeyName` is a REST-only field (`eddi-admin`). The MCP `setup_agent` / `create_api_agent` tools do not carry it — not to prevent reuse, which their `apiKey` already supports as a `${vault:...}` reference, but because the two things it *adds* (choosing the name of a newly created entry, and a value-must-match check on an existing one) are not needed to provision an agent and do not belong on a tool surface a model drives: name-squatting an entry an operator intends to create, and a per-request "does key X hold value V" oracle.

Naming, or pasting a reference to, a secret whose `allowedAgents` is narrowed is accepted — the legitimate flow is setup without deploy, widen the grant to the new agent's ID, deploy — but a brand-new agent cannot be on any existing grant list, so under `enforce` a `deploy: true` setup will end as `deployed: false`. The response says so up front in `resources.vaultWarning`. (Plaintext reuse simply skips such entries.)

### What rollback does with the vault

A setup that fails part-way rolls back the documents it created. It also removes the secret it vaulted — but only when nothing else can be referencing it: under `never` (unique per-agent names) it does; under `checksum` a freshly stored entry is a shared resource the moment a second setup with the same key runs, so it is left in place — a retry finds it by value and reuses it, and at worst it is one orphan. A caller-named entry is never rolled back for the same reason.

### Collision Prevention

A generated vault key is named `setup.<agent>.<timestamp>-<random>.apiKey`. The timestamp alone was not sufficient: two setups for agents with the same name landing in the same millisecond produced the same name, and `store` is an upsert, so one silently overwrote the other's credential. The random suffix is what makes the name unique; the timestamp is kept because it tells you when the entry was made.

A **caller-chosen** `vaultKeyName` has no such suffix, by design — that is the point of naming it. Creating one uses `ISecretProvider.storeIfAbsent`, an atomic create-if-absent (`INSERT … ON CONFLICT DO NOTHING` on PostgreSQL, an `insertOne` under the unique `(tenantId, keyName)` index on MongoDB), so two setups naming the same new key cannot overwrite each other: exactly one creates it. The other reuses the entry when it holds the same value, and fails — before anything is created — when it holds a different one. `store` stays the explicit upsert for rotation and the secrets REST API.

### Graceful Degradation

When the vault is disabled (no `EDDI_VAULT_MASTER_KEY`), the setup service logs a warning and falls back to plaintext storage. This ensures agent setup works in local development without requiring vault configuration.

A request carrying `vaultKeyName` is the exception: it fails with a clear error instead. Naming a vault entry is a request for one specific shared secret, and quietly writing the key in plaintext is not a smaller version of that.

> **Production recommendation:** Always set `EDDI_VAULT_MASTER_KEY` in production. The installer does this automatically.

---

## REST API

### Endpoints

All endpoints in this table are under the base path `/secretstore/secrets` and require the `eddi-admin` role. The [key names for agent authors](#key-names-for-agent-authors) are a separate endpoint.

| Method   | Path                         | Description                                            |
| -------- | ---------------------------- | ------------------------------------------------------ |
| `PUT`    | `/{tenantId}/{keyName}`      | Store a secret (JSON body: `{"value": …, "description": …, "allowedAgents": …, "allowedHosts": …, "sendAsData": …}`). A create under `enforce` must carry `allowedAgents` and `allowedHosts` |
| `PUT`    | `/{tenantId}/{keyName}/grant` | Replace `allowedAgents` (and optionally the description, `allowedHosts` and `sendAsData`) **without** the value — see [Changing a grant](#changing-a-grant-without-the-secrets-value), [Destination allow-list](#destination-allow-list-allowedhosts) and [Where in an httpcall a secret may go](#where-in-an-httpcall-a-secret-may-go-sendasdata). `?dryRun=true` previews the impact without writing |
| `POST`   | `/{tenantId}/{keyName}/grant/accept` | Confirm the `allowedAgents` and `allowedHosts` of a secret the listing marks `grantUnverified`. Body (optional): the two lists you reviewed; `409` with the current lists if they are no longer the stored ones — see [Grant lists are tagged](#grant-lists-are-tagged) |
| `POST`   | `/admin/accept-stored-grants` | Confirm the stored grant of every secret that needs it, in every tenant, and return them — for after a restore |
| `POST`   | `/{tenantId}/{keyName}/grant/agents/{agentId}` | Add one agent to `allowedAgents`, atomically and idempotently; never changes a `*` grant — see [Adding one agent](#adding-one-agent-to-a-grant). `?dryRun=true` previews |
| `DELETE` | `/{tenantId}/{keyName}`      | Delete a secret                                        |
| `GET`    | `/{tenantId}/{keyName}`      | Get secret **metadata only** (never returns plaintext) |
| `GET`    | `/{tenantId}`                | List all secrets for a tenant (metadata only)          |
| `GET`    | `/health`                    | Vault health check (provider status)                   |
| `POST`   | `/{tenantId}/rotate-dek`     | Install the tenant's next DEK generation and sweep rows onto it |
| `POST`   | `/admin/rotate-kek`          | Rotate the Master Key (KEK) — send over TLS only (EDDI does not enforce this) |
| `POST`   | `/{tenantId}/reset?confirm=true` | Delete **ALL** secrets and the DEK for a tenant — destructive; use when the master key changed and the old key is unavailable. Without `confirm=true` it is a `400` and nothing is deleted |
| `POST`   | `/admin/adopt-master-key?confirm=true` | Make the configured master key the vault's after the previous one was **lost** — never during an unfinished rotation. Lists the tenants that still need a reset and, when the checksum key was replaced, the grants it tagged anew |

> **⚠️ Important:** The `GET` endpoints return **metadata only** (`tenantId`, `keyName`, `createdAt`, `lastAccessedAt`, `lastRotatedAt`, `description`, `allowedAgents`, `allowedHosts`, `sendAsData`; the list endpoint adds `unrestrictedDestination`, `referencedBy` and, on a secret whose grant awaits confirmation, `grantUnverified`). Secret values are **write-only** — they can be stored and used by the engine but never retrieved via API. The integrity **checksum is not returned over REST**: it is a value keyed to the plaintext, and exposing it would give an offline attacker a target to test guesses against. It is kept internally only for de-duplication and value-match.

### Key names for agent authors

`GET /secretstore/keys` lists the names of the shared vault's keys for whoever builds agents (`eddi-admin` and `eddi-editor`). It is a separate resource: everything under `/secretstore/secrets` stays `eddi-admin` only.

```json
{
  "keys": [
    { "keyName": "anthropic-key", "state": "AVAILABLE", "description": "Shared by all teams" },
    { "keyName": "billing-key", "state": "AGENT_NOT_GRANTED" },
    { "keyName": "old-key", "state": "NO_HOST_LIMIT" }
  ],
  "incomplete": false,
  "workspacesEnforced": false
}
```

| State | Meaning | What an administrator does |
| --- | --- | --- |
| `AVAILABLE` | Open to every agent, or granted to the agent in `?agentId=`, and limited to named hosts (no host limit is asked of `signing`) | Nothing |
| `AGENT_NOT_GRANTED` | Granted to other agents only | [Adds the agent](#adding-one-agent-to-a-grant) |
| `NO_HOST_LIMIT` | May be sent to any host | Sets [`allowedHosts`](#destination-allow-list-allowedhosts) |

What a key is for decides which checks apply, so a client names it in `?usage=`:

| `usage` | Agent grant | Host limit |
| --- | --- | --- |
| `agent` (default) | The agent in `agentId` must be granted | Required |
| `knowledge-base` | The key must be open to every agent, because ingestion runs outside one | Required |
| `channel` | Not checked | Required |
| `signing` | Not checked | Not checked: a signing secret is never sent anywhere |

- It never returns a value, a grant list or a host list. The description comes only with an `AVAILABLE` key.
- The answer depends on the caller, so it is sent with `Cache-Control: private, no-store`.
- `agentId` counts only if the caller may edit that agent.
- With [workspaces](workspaces.md) enforced, a non-administrator gets neither the locked keys, nor keys reserved for other agents under any `usage`, nor the ones agent setup named after an agent (`setup.<agent>.….apiKey`).
- Never listed: secrets that users typed into a conversation, agents' private signing keys, and a space's own secrets, which its members see on the space endpoints.
- `incomplete` is `true` when keys may exist that are not in the answer. A client must not call such a key missing.
- `AGENT_NOT_GRANTED` appears only while `eddi.vault.grant-enforcement` is `enforce`. In the other modes a grant does not stop an agent from deploying or running. Group-level models and agent-test secrets check it in every mode.
- `workspacesEnforced` tells a client that members can store keys of their own in a workspace.
- `AVAILABLE` does not say that the key suits the provider you chose. A key limited to one provider's host fails at run time with another provider.
- The state is advice for the person choosing a key, not a control. A reference typed by hand is still checked at deploy time and whenever it is resolved, by the rules above.

### Response Examples

**`PUT /{tenantId}/{keyName}`** — the request body carries the plaintext value, an optional description, the agent grant list and the [destination allow-list](#destination-allow-list-allowedhosts). On a **create**, `allowedAgents` and `allowedHosts` are required under `eddi.vault.grant-enforcement=enforce` (the default) — send `["*"]` to grant every agent, or to allow any host, explicitly; under `warn` and `off` an omitted `allowedAgents` still defaults to `["*"]` and an omitted `allowedHosts` leaves the secret unrestricted ([Required on a create](#required-on-a-create)). On an **update** — rotating the value — an omitted `allowedAgents`, `allowedHosts` or `description` keeps what is stored: a rotation used to reset a narrowed grant to `["*"]` and wipe the description whenever the client did not restate them.

```json
{
  "value": "sk-...",
  "description": "OpenAI production key",
  "allowedAgents": ["*"],
  "allowedHosts": ["api.openai.com"]
}
```

It returns the vault reference:

```json
{
  "reference": "${vault:apiKey}",
  "tenantId": "default",
  "keyName": "apiKey"
}
```

**`GET /{tenantId}`** — returns metadata list:

```json
[
  {
    "tenantId": "default",
    "keyName": "apiKey",
    "createdAt": "2026-03-15T10:30:00Z",
    "lastAccessedAt": "2026-03-16T14:00:00Z"
  }
]
```

The real response also carries `lastRotatedAt`, `description`, `allowedAgents`, `allowedHosts`, `unrestrictedDestination` and `referencedBy` (see [Destination allow-list](#destination-allow-list-allowedhosts)); the example shows only the first fields.

> The stored integrity checksum is a **keyed** HMAC of the plaintext (not a plain SHA-256), so it cannot be brute-forced offline by anyone with database access and does not reveal equal values across rows or tenants. It is used only internally for de-duplication and value-match and is **never** included in an API response. A row written before the keyed form still carries a bare SHA-256; the next `POST /{tenantId}/rotate-dek` replaces it with the keyed form as it re-seals the row.

**`GET /health`** — returns vault provider status:

```json
{
  "status": "UP",
  "provider": "VaultSecretProvider",
  "available": true
}
```

When the vault is disabled or unavailable the endpoint answers `503` with the same body shape and `status: DOWN`.

**`POST /{tenantId}/reset?confirm=true`** — deletes every secret and the DEK for the tenant (without `confirm=true`: `400`, `{"error": "confirm=true is required", …}`):

```json
{
  "tenantId": "default",
  "secretsDeleted": 5,
  "message": "Vault reset for tenant 'default'. 5 secret(s) deleted, DEK removed. The next secret store operation will generate a fresh DEK with the current master key."
}
```

**`POST /{tenantId}/rotate-dek`** — installs the tenant's next DEK generation and
sweeps existing rows onto it:

```json
{
  "tenantId": "default",
  "secretsReEncrypted": 5,
  "message": "DEK rotated successfully. 5 secrets re-encrypted."
}
```

If the sweep does not finish, the call answers **500** and says so — the new
generation is still active, a row left behind by a concurrent write still opens and
a re-run moves it, and a row that could not be opened at all needs an operator:

```json
{
  "error": "DEK rotation failed: DEK rotation for tenant 'default': generation 3 is now the active key and every new value is sealed with it, but at least 2 sealed row(s) still name an older generation. A row left behind by a concurrent write still decrypts with the generation it names, which has not been deleted; the operation is safe to re-run, and a re-run moves it. A row that could not be opened at all (logged at ERROR for a secret, at WARN with its connection name for an OAuth grant, and counted in eddi_vault_reseal_failures_total) was already unreadable before this rotation and stays outstanding on every re-run: store such a secret again with its value, and have the user of such a grant reconnect the account (DELETE /connections/{name}/grant, then link it again)."
}
```

**`POST /admin/rotate-kek`** — rotates the master key:

Request body:
```json
{
  "oldMasterKey": "current-master-key",
  "newMasterKey": "a-new-master-key-16-chars-or-more"
}
```

Response:
```json
{
  "deksReEncrypted": 3,
  "message": "KEK rotated successfully. 3 DEKs re-encrypted. IMPORTANT: Update the EDDI_VAULT_MASTER_KEY environment variable to the new key and restart."
}
```

> **⚠️ Warning:** The `rotate-kek` endpoint transmits master keys in the request body. EDDI does not check that the request arrived over TLS, so make sure your ingress terminates TLS. The endpoint itself accepts a new key of 8 or more characters, but in production a key that fails the strength check (under 16 characters, or low-entropy) is refused. After rotation, update `EDDI_VAULT_MASTER_KEY` and restart.

### Key Rotation

EDDI supports two levels of key rotation.

#### DEK rotation is additive — it adds a generation

`POST /{tenantId}/rotate-dek` does **not** replace the tenant's key. A tenant holds
one DEK row per **generation**, and every ciphertext — a stored secret, and any
other sealed value written through a `SealedDataRotationParticipant`, such as an
[OAuth connection grant](connections.md#rotating-the-key-that-holds-them) — records
the generation that sealed it. Reading opens a value with the generation
it names, not with whichever one is newest.

Rotation runs three phases, and only the middle one is irreversible:

1. **Verify** — every existing generation is opened with the current KEK, so a wrong
   `EDDI_VAULT_MASTER_KEY` is discovered before anything is written. Every
   generation, not just the newest: the sweep below has to open the older ones, and
   finding that out mid-sweep is a discovery that belongs before the commit point.
2. **Commit** — the next generation is *inserted*. One statement, guarded by a
   unique key on `(tenant, generation)`, so two racing rotations produce one winner
   and one clean refusal. From here new values seal with the new key while every
   existing row still names a generation that exists and decrypts.
3. **Sweep** — rows move onto the new generation one at a time, each write guarded on
   the state the row was read in, so a `store` that landed in between is never
   overwritten with a re-seal of the value it replaced.

**Old generations are never deleted.** That is precisely what makes a half-finished
sweep harmless: a row the sweep did not reach still names a key that opens it.
Deleting the generation a row still names is the one action that would make a
partly swept tenant unreadable, so nothing here does it — and a resolve that finds
a named generation missing says so by name rather than failing as a decryption
error one layer down.

**A partial sweep is reported, and re-running finishes it.** The endpoint answers
**500** with a message stating that the new generation is active and every new value
seals with it, that at least *N* sealed rows still name an older generation, and
that the operation is safe to re-run. Re-running picks up exactly the rows the
previous run left **that can be opened**: a row the sweep merely did not win still
decrypts with the generation it names. A row that cannot be opened at all — a
secret whose ciphertext is corrupt, a grant sealed under a generation that no longer
exists — was already lost before the rotation, and stays in the *N* on every re-run
until an operator deals with it: store the secret again with its value, or have the
grant's user reconnect the account (`DELETE /connections/{name}/grant`, then link
it again). Rows are swept individually so that one
secret nobody can open does not strand the rest of the tenant on an older
generation for every future rotation as well. The same holds for OAuth grants:
a grant whose tokens cannot be opened (corrupt, or sealed under a generation that
no longer exists) used to end the grant sweep, leaving every grant after it on the
old generation; it is now skipped, logged as a `WARN` naming the connection, counted
in `eddi_vault_reseal_failures_total{participant="connection-grants"}` and included
in the "at least *N* rows" of the 500. Every other grant still moves. A grant that
keeps failing there cannot be opened at all — its user has to reconnect the account.

- Does NOT require a restart
- Recommended: rotate periodically or after personnel changes

#### KEK rotation

`POST /admin/rotate-kek` re-encrypts all tenant DEKs with a new master key:

- **Every generation of every tenant is re-wrapped**, not just the newest. A tenant
  part-way through a DEK sweep still has rows depending on an older generation, and
  leaving one behind on the old KEK is exactly the orphaned-key failure generations
  exist to prevent.
- Secret ciphertexts are NOT modified — only DEK wrappers change
- Requires restarting **every** replica with the new `EDDI_VAULT_MASTER_KEY` after
  rotation. Until then, the other replicas cannot open the re-wrapped DEKs and refuse
  to create new ones (see below) rather than wrap them under the retired key.

A new master key the production startup gate would reject is refused before anything
is written (`eddi.vault.allow-weak-master-key` lets a deployment *boot* on a weak key
to rotate off it, never rotate onto one). The rotation cannot be made atomic, so it
rolls back what it can and is ordered so that whatever it cannot roll back, a
**re-run with the same two keys** completes:

1. **New salt first.** A deployment still on the legacy salt migrates to a random one
   during the rotation, and that salt is persisted as *pending* before anything is
   wrapped under it. It used to exist only in memory until the end, so a failure
   half-way left DEKs wrapped under a KEK nobody could derive again.
2. **Verify** — every DEK, and the keyed-checksum key, must open with the old KEK *or
   the new one*; the second is what an interrupted run leaves behind. Anything that
   opens with neither stops the rotation before anything is written.
3. **Announce** — the vault's KEK check value is switched to the new KEK *before* any
   DEK is re-wrapped. A replica still on the old master key checks it before wrapping
   a new DEK and refuses, so no new tenant's key is wrapped under a KEK that is on its
   way out.
4. **Re-wrap** each DEK, guarded on the wrapping it was read with, then sweep again
   for a DEK another replica created in the meantime, then re-wrap the checksum key
   (so every stored keyed checksum keeps verifying).
5. **Promote** the pending salt.

A failure in step 3 or 4 rolls every DEK this run re-wrapped back to the old KEK and
restores the check value, so the vault is still readable under the master key it is
configured with, and the answer says the rotation can simply be retried. Only if that
rollback cannot finish either (the store is down) does the announcement stay: every
DEK then opens with one of the two keys, and the answer says re-running completes
the rotation. A failure in step 5 leaves every DEK on the new key and the pending
salt persisted; a re-run only promotes it. A replica restarted part-way
through with the new master key opens DEKs under either KEK and wraps new ones under
the new one. A DEK it cannot open — one the rotation did not reach, still under the
previous key — fails with a message saying to re-run the rotation, and does **not**
offer a tenant reset while a salt migration is pending: one re-run recovers it.

If a legacy-salt migration was interrupted after step 3 and the nodes were restarted
with the new key, everything keeps working and the unfinished rotation is easy to
forget. A later rotation from that key to another still succeeds when every DEK was
reached (DEKs under the pending salt are recognised). If some DEK was not reached, it
is still under the key before that, and the rotation refuses with a message saying
to finish the earlier rotation first — from the previous key to the current one.

A node that is about to wrap a new DEK checks the KEK check value both before and
after inserting it. A node that stalled across a rotation's announcement takes the
DEK it just inserted back out, before anything is sealed with it, and fails the
request. Otherwise a stale replica could leave a DEK — and, during a DEK rotation,
every secret swept onto it — under a KEK nobody runs any more.

#### Lost master key

The KEK check value records which KEK the vault uses, and every node refuses to wrap
a new DEK under any other. That is what protects a rotation from replicas still on
the retired key. From a node's point of view, though, a replica that simply has not
been restarted with a rotated key looks exactly like an operator who lost the old
key and configured a new one. After a lost key, every new secret for every tenant is
refused until the operator decides which case applies. That decision cannot be made
automatically.

When the previous master key is **gone for good**:

1. Stop every replica that still runs with the previous key, then start EDDI with the new
   `EDDI_VAULT_MASTER_KEY` on all of them. A replica left on the previous key can write
   grant tags the others refuse, until the grants are confirmed again (step 2).
2. `POST /secretstore/secrets/admin/adopt-master-key?confirm=true`. This does the
   following:
   - re-announces the check value with the configured key;
   - if the reserved `__eddi-system` tenant's DEKs no longer open, discards them and
     every sealed system value (the audit ledger pins a new key — see
     [audit-ledger.md](audit-ledger.md#signing-keys-and-rotation)), and likewise the
     keyed-checksum key if it no longer unwraps (`checksumKeyReset`; a new one is
     created on the next store). The GDPR erasure tombstone key is derived from that
     key, so a reset changes it too: guarded writes, erasures and permanent
     conversation deletes then fail closed until it is resolved as
     [The tombstone key](gdpr-compliance.md#the-tombstone-key) describes, and the
     answer's `message` says so;
   - when the keyed-checksum key was discarded, tags the grant lists of every secret
     anew as they are stored (their tags were made with that key) and returns them as
     `accept-stored-grants` does: `accepted` with the two lists each was tagged with,
     `unresolved` with those that were not. Review the `accepted` ones: nothing could
     check those lists. If that does not reach every secret, the answer carries `grantsNeedConfirmation: true` and says so
     in `message`: confirm them with `POST /secretstore/secrets/admin/accept-stored-grants`.
     Until then a secret it did not reach is refused. The adoption opens no new acceptance
     window and ends one that was still open: from then on a list changed outside EDDI is
     refused, in `auto` as in `enforce`;
   - answers with `tenantsNeedingReset`, the tenants whose DEKs the key cannot open.
3. If the answer says `checksumKeyReset: true`, **restart every other server**. A server
   reads that key once and keeps it in memory. One that still holds the replaced key cannot
   check the secrets tagged anew: it refuses them, or, if it was still inside its own upgrade
   period, goes on accepting them until its restart. It leaves the shared record and the new
   tags as they are, but what is stored or edited through it is refused by the others. If the
   listing marks a secret after the restarts, confirm it as above.
4. `POST /secretstore/secrets/{tenantId}/reset?confirm=true` for each tenant in
   `tenantsNeedingReset`, then store the secrets again.

Never call it while a KEK rotation is merely unfinished, or because one replica was
not restarted: in both cases the previous key still exists and `rotate-kek`
recovers everything. Adopting the wrong key makes every other replica refuse new
DEKs instead.

One case needs no call. A vault that holds no DEKs at all — started once with one
key, restarted with another before anything was stored — adopts the configured key
at startup, because nothing can be stranded.

#### Resetting a tenant

`POST /{tenantId}/reset?confirm=true` deletes every secret and every DEK generation of the tenant,
and — before the DEKs go — everything else sealed with them, such as the tenant's
[OAuth connection grants](connections.md); their users reconnect. Left in place those
values were not merely unreadable: the tenant's next DEK is generation 1 again, with
the same `dekId`, so every later read opened them with the wrong key and failed
authentication on every request. If discarding them fails, the reset stops with the
DEKs still in place and can be re-run. The reserved tenant `__eddi-system`, which
seals EDDI's own system values (the audit ledger's pinned key), cannot be reset.

#### Schema

Generations need one column and one index, and both are created on boot. Nothing to
run by hand on either backend:

| Backend | On boot |
| --- | --- |
| PostgreSQL | Adds `generation INTEGER NOT NULL DEFAULT 1` to `secret_vault_deks`, drops the column-level `UNIQUE (tenant_id)` constraint, and creates a unique index on `(tenant_id, generation)`. The old constraint is the blocker: while it stands a tenant cannot hold a second generation, so rotation has nowhere to write. It is an index rather than a constraint because only an index can be declared `IF NOT EXISTS`, and Postgres accepts one as an `ON CONFLICT` target just the same. |
| MongoDB | Backfills `generation` on existing DEK documents, *then* drops the legacy unique-on-`tenantId` index and creates a unique compound index on `(tenantId, generation)`. That order matters — the backfill runs first so every pre-generation document has a generation to be indexed on. |

A row written before generations existed reads as generation 1, which is what lets
every already-stored ciphertext keep working with no migration of the ciphertext
itself. During a rolling upgrade the two spellings coexist: a document with no
`generation` field and a document holding `generation: 1` both match generation 1.

### Input Validation

All path parameters (`tenantId`, `keyName`) are validated against `[a-zA-Z0-9._-]{1,128}` to prevent path traversal attacks.

## Observability

### Micrometer Metrics

The vault emits metrics under the `eddi.vault.*` namespace for Grafana/Prometheus monitoring:

#### SecretResolver Metrics

| Metric                      | Type    | Description                              |
| --------------------------- | ------- | ---------------------------------------- |
| `eddi.vault.cache.hits`     | Counter | Number of cache hits                     |
| `eddi.vault.cache.misses`   | Counter | Number of cache misses                   |
| `eddi.vault.resolve.errors` | Counter | Resolution failures (not-found, errors)  |
| `eddi.vault.grant.refusals` | Counter | Resolutions refused because the secret's grant leaves out the caller (`enforce`); a missing secret is not counted |
| `eddi.vault.resolve.time`   | Timer   | Duration of provider resolution calls    |

#### VaultSecretProvider Metrics

| Metric                       | Type    | Description                                |
| ---------------------------- | ------- | ------------------------------------------ |
| `eddi.vault.resolve.count`   | Counter | Total resolve operations                   |
| `eddi.vault.store.count`     | Counter | Total store operations                     |
| `eddi.vault.delete.count`    | Counter | Total delete operations                    |
| `eddi.vault.rotate.count`    | Counter | Total rotation operations (DEK + KEK)      |
| `eddi.vault.grant.update.count` | Counter | Successful grant edits (`PUT …/grant`) — counted apart from stores so a spike in widening is visible |
| `eddi.vault.errors.count`    | Counter | Total error count (persistence + crypto)   |
| `eddi.vault.resolve.duration`| Timer   | Duration of resolve operations             |
| `eddi.vault.store.duration`  | Timer   | Duration of store operations               |
| `eddi.vault.legacy.unbound.opened.count` | Counter | Values that opened only through the no-AAD legacy fallback — see [Envelope encryption](#envelope-encryption) |
| `eddi.vault.grant.binding.tagged.count` | Counter | Secrets whose grant lists were given their tags after the fact (existing rows during the upgrade window, or an administrator's confirmation) |
| `eddi.vault.grant.binding.refused.count` | Counter | Reads refused because a grant list has no valid tag — see [Grant lists are tagged](#grant-lists-are-tagged) |
| `eddi.vault.reseal.failures` | Counter | Rows a DEK-rotation sweep could not open, tagged `participant` (`connection-grants` for OAuth grants) |

## Manager — Secrets Admin Page

The EDDI Manager includes a dedicated **Secrets Admin** page at `/manage/secrets` for managing vault entries through the UI.

### Features

- **Namespace filtering** — select tenant ID to scope the view
- **Secrets table** — displays `keyName`, `createdAt`, and `lastAccessedAt` (the checksum is internal and not returned over the API)
- **Add Secret** — dialog with masked password input (eye toggle, `autoComplete="new-password"`)
- **Delete Secret** — confirmation dialog before permanent deletion
- **Vault Health** — live status badge showing vault online/offline state

The page itself is for administrators. In the configuration editors, an editor picks from the [key names](#key-names-for-agent-authors) instead. A locked key is not inserted; the picker says why and offers a request text to copy for an administrator.

### Security

- `autoComplete="off"` on key name input prevents browser caching
- `autoComplete="new-password"` on value input prevents browser caching
- React state is cleared immediately on dialog close or submission
- Secret values are **never displayed** — the API only returns metadata

## Security Measures

### Log Redaction

`SecretRedactionFilter` applies pre-compiled regex patterns to all log messages:

| Pattern                       | Replacement               | Example                                                 |
| ----------------------------- | ------------------------- | ------------------------------------------------------- |
| OpenAI keys (`sk-...`)        | `sk-<REDACTED>`           | `sk-abc123...` → `sk-<REDACTED>`                        |
| Anthropic keys (`sk-ant-...`) | `sk-ant-<REDACTED>`       | `sk-ant-api03-...` → `sk-ant-<REDACTED>`                |
| Bearer tokens (20+ characters, scheme in any case) | `Bearer <REDACTED>` | `bearer eyJhb...` → `Bearer <REDACTED>`; a word ending in "bearer" is not the scheme |
| API key params                | `apikey=<REDACTED>`       | `apikey=secret123` → `apikey=<REDACTED>`                |
| Google (`AIza…`), xAI (`xai-…`), Groq (`gsk_…`), GitHub (`ghp_…`, `github_pat_…`), Slack (`xoxb-…` and siblings), AWS access key ids (`AKIA…`/`ASIA…`), bare JWTs (`eyJ….eyJ….…`) | `<REDACTED>` | `xoxb-1234-…` → `<REDACTED>` |
| `Authorization: Basic\|Bearer\|Token\|Digest …` | `Authorization: Basic <REDACTED>` | the credential after the scheme word, which the name rule (stopping at the space) used to leave — of any length, so a short bearer token below the Bearer rule's floor is caught here. A `Digest` header loses its whole directive list (`username`, `nonce`, `response`, …), not only the first token |
| `Basic <base64>` with no header name in front | `Basic <REDACTED>` | only when the token decodes to `user:password` (printable text around a colon), so `Basic configuration` stays prose |
| `Ocp-Apim-Subscription-Key: …` (`api-key:` / `x-api-key:` are matched by the API key rule) | `Ocp-Apim-Subscription-Key: <REDACTED>` | |
| Database connection-string password (`mongodb(+srv)://`, `postgres(ql)://`, `mysql://`, `redis(s)://`, `amqp(s)://`) | `mongodb://user:<REDACTED>@host` | the host stays legible |

> A bare `${vault:...}` reference is deliberately **not** redacted — it is a pointer, not a secret, and hiding it removes exactly the information an approver needs to judge a request. A reference followed by extra value material (`${vault:k}SECRET-TAIL`) **is** redacted as a whole.

### Export Sanitization

`SecretScrubber` removes plaintext secrets from agent export (backup) payloads — detected by field name, by credentials embedded in a URL, and by Shannon entropy — replacing each with `${vault:REDACTED}`. This prevents secrets from leaking when agents are shared or exported. A document the scrubber cannot parse (for example one nested deeper than the parser's 1,000-level limit) is never exported as it stands: the export fails, or stops writing the snippet or schedule section at that document, and an agent sync skips that document (or fails, when it is the agent itself). Existing `${vault:...}` / `${eddivault:...}` references are deliberately left intact: a reference is a pointer to a secret, not the secret itself.

Its name rules are never narrower than the configuration read redaction below: every field name that read hides by its name alone — `connectionString`, `nonAzureApiKey`, `secretAccessKey`, any name ending in `apiKey` or `secretKey`, and inside a `queryParams` map `key`, `sig`, `signature`, `subscriptionKey`, `accessKey`, … — is also redacted from an export, whatever the value looks like. (Before, a low-entropy literal such as `nonAzureApiKey: "my-litellm-master-key"` was hidden on `GET` and exported in clear.)

The entropy check skips what is a pointer rather than a value: a dotted path into the template data (`properties.trackingObj`, `memory.current.output`, `userInfo.userId`, and so on: a template root followed by identifier segments), such as a behavior rule's `valuePath` or an LLM task's `pathToTargetArray`. When a value carries a `${vault:…}` reference beside other text, its JSON member names (when they hold no digit) and the template paths inside its Qute expressions are not judged either, so an httpcall body template that holds one reference is exported as written; a literal inside an expression (`{properties.t.or('…')}`) still is. A relative request path of word-like segments (`/administration/agents/setup`) is judged segment by segment, and one with a segment of four or more characters mixing letters and digits is judged whole (a version segment such as `v1` does not count). An `id` made only of letters and `_`, `-` or `.` (an LLM task's `googleWorkspaceAssistant`) and a connection's `authType` skip the entropy check. A letters-only credential cut into relative-path segments shorter than 14 characters is accepted on the export for the same reason: it cannot be told from a camelCase route. These exemptions apply to the export only; the checks that keep a value out of storage (the legacy-properties migration, change notes) judge every value without them. A path segment made only of identifier characters is accepted on purpose (`vars.AbCdEf…` is exported as written), since nothing tells it apart from a long property name. A credential-named field is still redacted wherever it appears.

### Configuration Read Redaction

`ConfigSecretRedactor` is applied by the LLM, MCP-calls, httpcalls, RAG and channel stores whenever a caller who is not `eddi-admin` reads a document (including `?version=` reads and MCP `read_resource`). A plaintext credential — by field name anywhere in the document, by header name in a header map, as a userinfo password or credential-named query value in a URL, or by shape in an httpcall body — is replaced; a `${vault:…}`, `${vars:…}`, `${connection:…}` or `${caller:…}` reference is returned as it is. A write that carries the marker back is refused with a `400` naming the fields. Details in [Security → Editors never read a plaintext credential back](security.md#editors-never-read-a-plaintext-credential-back).

### Memory Protection

- **HTTP headers**: Sensitive headers (`Authorization`, `X-Api-Key`, etc.) are scrubbed before storing HTTP request details in conversation memory
- **Property values**: Secret-scoped properties store only vault references, never plaintext
- **User input**: When `scope == secret`, the raw `input:initial` is removed from the conversation step

### Persistence Error Handling

Both MongoDB and PostgreSQL persistence implementations wrap all database exceptions in `PersistenceException` (unchecked). This ensures:
- Consistent error handling across database backends
- No silent failures — all persistence errors surface to the caller
- Clear error messages with context (tenant ID, key name, operation)
