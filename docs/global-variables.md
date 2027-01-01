# Global Variables

EDDI includes a built-in global variable store for managing configuration values like default LLM model names, API base URLs, temperature settings, and feature flags. Variables are **scoped per tenant** — single-tenant deployments use `"default"` implicitly, while multi-tenant deployments can maintain separate variable sets per tenant. Unlike secrets, global variables are **not encrypted** and are **fully visible** in the UI and logs.

## Architecture

```text
┌─────────────────┐     ┌──────────────────┐     ┌──────────────────┐
│  Configuration   │────>│ GlobalVariable   │────>│  GlobalVariable  │
│  (JSON configs)  │     │ Resolver         │     │  Store           │
│  ${vars:..}   │     │ (regex + cache)  │     │  (MongoDB/PG)    │
└─────────────────┘     └──────────────────┘     └──────────────────┘
        │
        ▼
┌─────────────────┐
│  Template Layer  │
│  {vars.<key>}  │
│      (Qute)      │
└─────────────────┘
```

### Core Components

| Component | Package | Purpose |
|-----------|---------|---------|
| `GlobalVariable` | `configs.variables.model` | Record: `tenantId`, `key`, `value`, `description`, `exportable` |
| `IGlobalVariableStore` | `configs.variables` | Persistence interface (non-versioned, tenant-scoped key-value) |
| `GlobalVariableStore` | `configs.variables.mongo` | MongoDB implementation (`globalvariables` collection, composite `_id: tenantId/key`) |
| `PostgresGlobalVariableStore` | `datastore.postgres` | PostgreSQL implementation (`global_variables` table, PK: `(tenant_id, key)`) |
| `GlobalVariableResolver` | `configs.variables` | Resolves `${vars:...}` references with Caffeine cache |
| `IRestGlobalVariableStore` | `configs.variables.rest` | JAX-RS REST interface |
| `RestGlobalVariableStore` | `configs.variables.rest` | REST implementation with key validation and cache invalidation |

## Two Access Syntaxes

Global variables are available through two complementary syntaxes:

### 1. Template Syntax: `{vars.<key>}`

Available in LLM task system prompts and other template contexts. Resolved by the Qute template engine at template processing time.

> **Default tenant only.** `{vars.<key>}` always reads the `default` tenant's variables. To read another tenant's variable use the late-binding form `${vars:tenantId/<key>}`.

```text
You are an AI assistant powered by {vars.default-model}.
Always respond at temperature {vars.default-temperature}.
```

### 2. Late-Binding Syntax: `${vars:<key>}` / `${vars:tenantId/<key>}`

Available in LLM task parameters, HTTP call configurations, MCP/A2A settings, embedding configs, connections, and even the `type` field that selects the LLM provider (the full list is under [Where References Work](#where-references-work)). Resolved by `GlobalVariableResolver` at runtime, after template processing but before vault secret resolution.

Supports two forms, mirroring the vault's pattern:

| Form | Syntax | Behavior |
|------|--------|----------|
| **Short form** | `${vars:key}` | Uses the context tenant (defaults to `"default"`) |
| **Full form** | `${vars:tenantId/key}` | Uses the explicit tenant |

```json
{
  "type": "${vars:default-provider}",
  "parameters": {
    "modelName": "${vars:default-model}",
    "apiKey": "${vault:openai-api-key}",
    "baseUrl": "${vars:api-base-url}"
  }
}
```

Multi-tenant example:
```json
{
  "parameters": {
    "modelName": "${vars:tenant-a/default-model}"
  }
}
```

### When to Use Which

| Syntax | Where It Works | When to Use |
|--------|---------------|-------------|
| `{vars.<key>}` | System prompts, template-processed strings | Dynamic prompt content that changes per-deployment |
| `${vars:<key>}` | Everywhere (params, URLs, headers, type) | Operational config that affects infrastructure |

### Resolution Order

EDDI resolves configuration values in a strict three-step order:

```text
1. Qute templates          →  {vars.x}, {snippets.x}, {properties.x}, etc.
2. Global variables         →  ${vars:x}   ← this feature
3. Vault secrets           →  ${vault:x}
```

This ordering is important: a **variable's value** can be a `${vault:x}` (or `${connection:x}`) reference, which is resolved in the later step, so `${vars:x}` can resolve through to a secret. The reverse does not work: variables are resolved first, so a vault secret whose stored value contains `${vars:y}` is not expanded.

Because a variable can point at a secret, **only an `eddi-admin` may store a variable whose value contains a `${vault:...}`, `${eddivault:...}` or `${connection:...}` reference**; an editor's `PUT` answers `403`. Otherwise an editor could redirect a deployed agent's credentials past the deploy-time grant check.

**A destination read from a variable needs a credential from the vault.** With `authorization.enabled=true` and workspaces off, every editor can change a variable, so a configuration that pairs a *plaintext* credential with a host, endpoint or provider from `${vars:…}` is refused when the request or model is built. See [Security](security.md#editors-never-read-a-plaintext-credential-back).

> **⚠️ Nesting is not supported.** `${vars:${vault:x}}` and `${vault:${vars:x}}` will NOT work. Each resolution layer operates independently on the fully-resolved output of the previous layer.

### Assembled references are refused

A `${vault:...}`, `${connection:...}` or `${caller:...}` reference must be written **whole**: either literally in the configuration, or as the entire content of one variable. If a reference exists only because variable values (or a variable and the text around it) were joined, for example one variable holding `${vau` and another `lt:x}`, resolution throws instead of resolving it. See [security.md](security.md) for the reasoning.

## Where References Work

`${vars:...}` references are resolved in these pipeline callsites:

| Configuration Type | Fields Resolved |
|-------------------|-----------------|
| **LLM Task** (`langchain.json`) | `type` (provider selection), all template parameters |
| **Chat Model Registry** | All model parameters before model creation |
| **HTTP Calls** (`httpcalls.json`) | URL, request body, headers, query parameters |
| **MCP Tool Providers** | API keys, server URLs |
| **A2A Tool Providers** | API keys, agent URLs |
| **Embedding Model Factory** | All embedding model parameters |
| **Embedding Store Factory** | All embedding store parameters |
| **Connections** | Credential headers and parameters (`CredentialReferenceResolver`) |

The list is not exhaustive: any code path that goes through `GlobalVariableResolver` or `CredentialReferenceResolver` resolves `${vars:...}`.

> **Channel integrations are not on this list.** `ChannelTargetRouter` resolves the platform config of a channel integration (Slack bot tokens, signing secrets, …) through `SecretResolver`, which understands `${vault:...}` only. A `${vars:...}` reference placed there is passed through verbatim to the channel API.

## REST API

All endpoints require the `eddi-admin` or `eddi-editor` role.

**Keys starting with `platform.` are reserved for administrators.** They hold the
platform's own settings — `platform.operator` is the Platform Operator's
configuration, which the Manager trusts to decide which agent is the operator and
which prompt an Upgrade re-provisions. A `PUT` or `DELETE` of such a key (in any
tenant, matched case-insensitively) by anyone but `eddi-admin` answers `403` with
`{"error": "...", "reservedPrefix": "platform."}`. Reads are unchanged. A
write or delete, refused or not, is recorded on the audit ledger as an
administrative action like every other `PUT`/`DELETE` here — when
`eddi.audit.admin-actions.enabled` is on (the default) and the ledger is
available; a record that cannot be written is logged and does not change the
answer, so do not treat the ledger as a complete list of attempts.

With [workspaces](workspaces.md) enforced, deployment-wide (`default` tenant) variables can be changed only by an `eddi-admin`, and a non-admin may read only the `default` tenant and the tenants of their own spaces (`403` otherwise). A space's tenant is always stored with `exportable: false`, whatever the request body says.

### Endpoints

| Method | Path | Description |
|--------|------|-------------|
| `GET` | `/variablestore/variables/{tenantId}` | List all variables for a tenant |
| `GET` | `/variablestore/variables/{tenantId}/{key}` | Get a single variable by tenant and key |
| `PUT` | `/variablestore/variables/{tenantId}/{key}` | Create or update a variable |
| `DELETE` | `/variablestore/variables/{tenantId}/{key}` | Delete a variable |

> **Single-tenant shortcut:** Use `default` as the tenantId for single-tenant deployments.

### ID Validation

Both `tenantId` and `key` must match the pattern `[a-zA-Z0-9_.\-]+`:

| Valid ✅ | Invalid ❌ |
|---------|-----------|
| `default` | `has space` |
| `tenant-a` | `key=value` |
| `api.base-url` | `key/path` |
| `feature_flag_v2` | `special!char` |

### Response Examples

**`GET /variablestore/variables/default`**:

```json
[
  {
    "tenantId": "default",
    "key": "default-model",
    "value": "gpt-6.2-sol",
    "description": "The default LLM model used by all agents",
    "exportable": true
  },
  {
    "tenantId": "default",
    "key": "api.base-url",
    "value": "https://api.openai.com",
    "description": "OpenAI API base URL",
    "exportable": false
  }
]
```

**`PUT /variablestore/variables/default/default-model`** — request body:

```json
{
  "key": "default-model",
  "value": "gpt-6-luna",
  "description": "The default LLM model used by all agents",
  "exportable": true
}
```

**`GET /variablestore/variables/default/missing-key`** — returns `404 Not Found`.

## Caching

Global variables are cached in a Caffeine cache with a **2-minute TTL** (configurable). This means:

- Variables load once from the database, then serve from cache
- After creating/updating/deleting a variable via the REST API, changes take effect **immediately** (the REST endpoint invalidates the cache)
- If the database is updated directly (outside the REST API), changes appear within 2 minutes

### Configuration

```properties
# Cache TTL for global variables (default: 2 minutes)
eddi.variables.cache-ttl-minutes=2
```

### Agents Approved for a Personal Knowledge Base

A change of a variable takes back the approval of every agent that names it, for every
[personal knowledge base](rag.md#approving-an-agent-for-a-personal-knowledge-base), until its owner approves the agent
again. Until then the agent answers without that knowledge base and says so. Tell the owners before you change a
variable many agents use.

### Downstream Cache Invalidation

When global variables change, downstream caches that were built with old variable values need to be evicted. The `GlobalVariableResolver` supports an **invalidation listener** pattern:

- **ChatModelRegistry** registers a listener that clears all cached model instances when variables change
- This ensures that if you change `${vars:default-model}` from `gpt-6.2-sol` to `gpt-6-luna`, all agents pick up the new model on their next request

## Use Cases

### Fleet-Wide Model Switching

Set a default model for all agents:

```bash
# Set the variable (default tenant)
curl -X PUT http://localhost:7070/variablestore/variables/default/default-model \
  -H "Content-Type: application/json" \
  -d '{"key": "default-model", "value": "gpt-6.2-sol", "description": "Fleet default"}'
```

Reference it in all agents' `langchain.json`:
```json
{
  "type": "${vars:default-provider}",
  "parameters": {
    "modelName": "${vars:default-model}"
  }
}
```

(`modelName` is the model key for most providers; Ollama uses `model`. See [LLM Parameters](llm-parameters.md).)

Switch all agents at once:
```bash
curl -X PUT http://localhost:7070/variablestore/variables/default/default-model \
  -H "Content-Type: application/json" \
  -d '{"key": "default-model", "value": "gpt-6-luna"}'
```

### Multi-Tenant Model Switching

Set a different default model per tenant:

```bash
# Tenant A uses GPT
curl -X PUT http://localhost:7070/variablestore/variables/tenant-a/default-model \
  -H "Content-Type: application/json" \
  -d '{"key": "default-model", "value": "gpt-6.2-sol"}'

# Tenant B uses Claude
curl -X PUT http://localhost:7070/variablestore/variables/tenant-b/default-model \
  -H "Content-Type: application/json" \
  -d '{"key": "default-model", "value": "claude-sonnet-5-5"}'
```

Reference in agent config:
```json
{
  "parameters": {
    "modelName": "${vars:default-model}"
  }
}
```

### Environment-Specific API Endpoints

```json
{
  "key": "api-gateway-url",
  "value": "https://staging.api.example.com",
  "description": "API gateway URL (changes between staging/production)",
  "exportable": false
}
```

### Feature Flags

```json
{
  "key": "enable-rag",
  "value": "true",
  "description": "Toggle RAG context injection"
}
```

### System Prompt Injection

```text
You are an AI assistant for {vars.company-name}.
Your default language is {vars.default-language}.
Current API version: {vars.api-version}.
```

## Comparison: Global Variables vs Secrets vs Properties vs Snippets

| Aspect | Global Variables | Secrets Vault | Properties | Snippets |
|--------|-----------------|---------------|------------|----------|
| **Purpose** | Operational config | Sensitive credentials | Per-user/conversation state | Reusable prompt text |
| **Scope** | Per-tenant (all agents) | Per-tenant | Per-user or per-conversation | Deployment-wide |
| **Encryption** | None | AES-256-GCM | None | None |
| **Visibility** | Fully visible | Write-only | Fully visible | Fully visible |
| **Template syntax** | `{vars.<key>}` | — | `{properties.<key>}` | `{snippets.<name>}` |
| **Late-binding** | `${vars:<key>}` or `${vars:tenantId/<key>}` | `${vault:<key>}` or `${vault:tenantId/<key>}` | — | — |
| **Versioned** | No | No | No | Yes |
| **REST path** | `/variablestore/variables/{tenantId}` | `/secretstore/secrets/{tenantId}` | via PropertySetter | `/snippetstore/snippets` |
| **Caching** | 2 min (per-tenant) | 5 min | No cache | 5 min |
| **Export** | Configurable (`exportable`) | Always scrubbed | Per-user | Included |

### Decision Guide

- **Need to store an API key?** → Use the **Secrets Vault** (`${vault:...}`)
- **Need to change the LLM model for all agents?** → Use a **Global Variable** (`${vars:...}`)
- **Need to remember a user's name across conversations?** → Use **Properties** with `scope: longTerm`
- **Need reusable system prompt instructions?** → Use **Prompt Snippets** (`{snippets.<name>}`)
