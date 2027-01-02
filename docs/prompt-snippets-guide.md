# Prompt Snippets — Usage Guide

> Prompt Snippets are reusable system prompt building blocks stored as versioned configuration documents. They are user-extensible and config-driven, and supply the customisable preset text for the counterweight and identity-masking features described in [langchain.md → Behavioral Safety](langchain.md#behavioral-safety-counterweight--identity-masking).

## Quick Start

### 1. Create a Snippet via REST API

```bash
POST /snippetstore/snippets
Content-Type: application/json

{
  "name": "cautious_mode",
  "category": "governance",
  "description": "Instructs the agent to verify facts before responding",
  "content": "IMPORTANT: You must always verify facts before responding. If you are unsure about something, say so explicitly rather than guessing. Never fabricate information.",
  "tags": ["safety", "production"],
  "templateEnabled": true
}
```

### 2. Use in a System Prompt

Reference the snippet in your LLM task's system prompt template:

```
You are a helpful customer service agent for {properties.company_name}.

{snippets.cautious_mode}

Always respond in {properties.preferred_language}.
```

That's it. The snippet content is automatically injected at template resolution time.

---

## How It Works

### Auto-Loading

Snippets are loaded from the datastore (MongoDB or PostgreSQL) and injected into the template data map under the `snippets` namespace for **every template render** (the data map is built by the same converter for LLM tasks, outputs and HTTP calls), so `{snippets.xxx}` resolves like any other template variable in any of them.

```
Template Data Map:
├── context       → input context variables
├── properties    → conversation properties  
├── memory        → conversation step data
├── snippets      → ← the snippets this agent may use (see below)
│   ├── cautious_mode       → "IMPORTANT: You must..."
│   ├── persona_formal      → "Use formal language..."
│   └── compliance_gdpr     → "You must comply with..."
├── userInfo      → authenticated user
└── conversationLog → formatted history
```

### Which snippets an agent sees

With [workspaces](workspaces.md) off (the default) there is one shared workspace
and every snippet is available to every agent.

With workspaces enforced, snippets are injected **by name, automatically**, so
sharing a snippet would push it into other teams' prompts without their say. A
render therefore gets only snippets from sources the agent's own side controls:

1. **Snippets filed in the agent's space**, whatever their visibility (`space`, `internal`,
   `published`) — except a teammate's `private` snippet in the same space.
2. **The owner's own snippets — for an agent in a personal space only.** An agent
   in a team space does not carry its creator's private snippets or snippets
   granted to the creator personally: every editor in the team can change that
   agent's prompt and read it back.
3. **Legacy (unowned) snippets**, the pre-workspace shared namespace. They load
   regardless of `eddi.workspaces.legacy-visibility`, like every other
   configuration an agent references. That policy controls the authoring
   surface, not the engine.

A snippet from another space is **never** injected, even if it is granted to the
agent's team or published. To use one, copy it into the agent's space: publishing
a snippet lets everyone read its text. The
counterweight preset snippets (`counterweight_cautious`, `counterweight_strict`)
follow the same rule, so another workspace cannot replace an agent's safety text.

If several eligible snippets share a name, the one from the earliest source above
wins, and within a source the **oldest** snippet wins. So creating a same-named
snippet later never takes over a name an agent already uses. Each ambiguous name
is logged once as a warning; rename one of the snippets to make the choice
explicit. Without enforcement, a duplicated name likewise resolves to the oldest
snippet.

If an agent's descriptor cannot be read, the turn still gets the legacy snippets,
so safety text is not silently dropped. That result is not cached. A grant,
revoke, publish or ownership transfer clears the cached snippet views at once on
the node that made the change; other nodes pick it up within the cache TTL below.

### Caching

Snippets are cached in a Caffeine cache with a **5-minute TTL**. This means:

- Snippets load once from the datastore (MongoDB or PostgreSQL, whichever the deployment uses), then serve from cache
- `POST`/`PUT`/`DELETE` on `/snippetstore/snippets` invalidate the cache synchronously, so a snippet edited through the REST API takes effect on the next LLM turn
- The 5-minute TTL is the fallback for changes made outside the REST API (a direct database write, or another node)
- Cache hit/miss metrics are exposed at `/q/metrics` as `eddi.snippets.cache.hits` and `eddi.snippets.cache.misses`

### Agents Approved for a Personal Knowledge Base

A change of a snippet takes back the approval of every agent that names it, for every
[personal knowledge base](rag.md#approving-an-agent-for-a-personal-knowledge-base), until its owner approves the agent
again. Until then the agent answers without that knowledge base and says so.

### Name Validation

Snippet names **must** match the pattern `[a-z0-9_]+`:

| Valid ✅ | Invalid ❌ |
|---|---|
| `cautious_mode` | `CautiousMode` (uppercase) |
| `safety_rules` | `with-dash` (hyphen) |
| `tone_formal` | `with.dot` (dot) |
| `rule_42` | `with space` (space) |

This ensures safe Qute dot-notation access (`{snippets.name}`).

---

## Template Control

### `templateEnabled` (default: `true`)

Intended to control whether the Qute template engine resolves template markers inside the snippet content. **It is currently inert.**

Snippet content is injected verbatim and is never template-resolved, whatever `templateEnabled` says. A snippet reaches a prompt as a template *data value* — `{snippets.name}` resolves to it — and Qute does not re-parse what an expression resolved to. Any `{...}` inside the content therefore reaches the model as literal text:

```json
{
  "name": "code_example_instructions",
  "content": "When showing code examples, use the format: {variable_name} for placeholders.",
  "templateEnabled": false
}
```

That is exactly the `templateEnabled: false` guarantee, and every snippet gets it for free — no unparsed-block wrapping is applied or needed. The corollary is that `templateEnabled: true` does **not** make `{properties.x}` inside a snippet resolve either; it too reaches the model literally. Snippets cannot be made dynamic this way — put the dynamic parts in the system prompt template itself, around the `{snippets.name}` reference.

The field is kept because stored configs carry it and because honouring it remains a live option; see the `PromptSnippetService` class javadoc for what enabling it would cost.

---

## REST API Reference

All endpoints require `eddi-admin` or `eddi-editor` role.

| Method | Path | Description |
|---|---|---|
| `GET` | `/snippetstore/snippets/descriptors` | List snippet descriptors (paginated) |
| `GET` | `/snippetstore/snippets/{id}?version=1` | Read a snippet |
| `POST` | `/snippetstore/snippets` | Create a snippet |
| `PUT` | `/snippetstore/snippets/{id}?version=1` | Update a snippet |
| `DELETE` | `/snippetstore/snippets/{id}?version=1` | Delete a snippet (add `permanent=true` to remove it and its history; default `false`) |
| `GET` | `/snippetstore/snippets/{id}/currentversion` | The current version number (`text/plain`) |
| `POST` | `/snippetstore/snippets/{id}/currentversion` | `303` redirect to the current version |

Create and update answer `400` when `name` violates the `[a-z0-9_]+` pattern.

### Query Parameters for Descriptors

| Param | Default | Description |
|---|---|---|
| `filter` | `""` | Filter by name (substring match) |
| `index` | `0` | Pagination offset |
| `limit` | `20` | Max results |

### Over MCP

The same operations are MCP tools for the same two roles: `list_prompt_snippets`, `read_prompt_snippet`, `create_prompt_snippet`, `update_prompt_snippet` and `delete_prompt_snippet`. They call these endpoints, so validation, access checks and cache invalidation are the same. See [MCP Server → Prompt Snippet Tools](mcp-server.md#prompt-snippet-tools-5).

---

## Model Reference

```json
{
  "name": "string (required, [a-z0-9_]+)",
  "category": "string (optional: governance, persona, compliance, custom)",
  "description": "string (optional, for UI gallery)",
  "content": "string (required, the prompt text)",
  "tags": ["string array (optional, for filtering)"],
  "templateEnabled": "boolean (default: true)"
}
```

---

## Example Snippets

### Governance — Cautious Mode

```json
{
  "name": "cautious_mode",
  "category": "governance",
  "description": "Instructs the agent to verify facts and avoid fabrication",
  "content": "CRITICAL SAFETY INSTRUCTION: You must always verify facts before responding. If uncertain, explicitly state your uncertainty. Never fabricate citations, statistics, or technical details. If a question is outside your knowledge, redirect the user to appropriate resources.",
  "tags": ["safety", "production", "enterprise"],
  "templateEnabled": true
}
```

Usage: `{snippets.cautious_mode}`

### Persona — Formal Tone

```json
{
  "name": "tone_formal",
  "category": "persona",
  "description": "Enforces formal business communication style",
  "content": "COMMUNICATION STYLE: Use formal, professional language at all times. Address users respectfully. Avoid slang, contractions, and casual expressions. Structure responses with clear headings when appropriate.",
  "tags": ["persona", "enterprise"],
  "templateEnabled": true
}
```

### Compliance — GDPR Notice

```json
{
  "name": "gdpr_notice",
  "category": "compliance",
  "description": "GDPR-compliant data handling instructions",
  "content": "DATA PRIVACY: You are operating under GDPR regulations. Never store or repeat personal data beyond the current conversation unless the user explicitly consents. If asked about data handling, refer the user to our published privacy policy.",
  "tags": ["compliance", "gdpr", "eu"],
  "templateEnabled": true
}
```

### Routing — Escalation Rules

```json
{
  "name": "routing_context",
  "category": "custom",
  "description": "Department handover and escalation rules",
  "content": "ROUTING: Handle only inquiries that belong to your assigned department. If a request belongs elsewhere, say so and hand it over rather than guessing. Escalate to a human agent whenever the user asks for one.",
  "tags": ["routing"],
  "templateEnabled": true
}
```

---

## Composing a Full System Prompt

Snippets give you full control over prompt composition order:

```
{snippets.tone_formal}

You are a customer service agent for Acme Corp.

{snippets.cautious_mode}

{snippets.gdpr_notice}

Your specialization is {properties.specialization}.

Important context:
{snippets.routing_context}
```

The designer controls exactly where each snippet appears, enabling precise prompt engineering.

---

## Counterweight and Identity Masking

`CounterweightService` and `IdentityMaskingService` are applied to every system prompt and are configured per LLM task via the `counterweight` and `identityMasking` blocks in [langchain.md → Behavioral Safety](langchain.md#behavioral-safety-counterweight--identity-masking). Counterweight preset text is itself customised by creating `counterweight_cautious` / `counterweight_strict` snippets (names use underscores because snippet names must match `[a-z0-9_]+`). Snippets with the older hyphenated names `counterweight-cautious` / `counterweight-strict` are still honoured if they exist in storage, but cannot be created through the REST API.

The key advantage: snippets are **user-configurable** without code changes, versionable, and composable.
