# Agent-to-Agent (A2A) Protocol

> **Status:** Available since EDDI v6.0.0; conformant to A2A 1.0 in the release after 6.5  
> **Spec:** [A2A Protocol](https://a2a-protocol.org/latest/specification/) — EDDI is pinned to **A2A 1.0** (specification release [v1.0.1](https://github.com/a2aproject/A2A/releases)) and still serves **0.3** peers and the **pre-0.2** `tasks/send` call EDDI spoke until 6.5

EDDI implements the Agent-to-Agent (A2A) protocol for distributed peer-to-peer agent communication. Agents can **expose** their capabilities via Agent Cards, and **consume** remote A2A agents as tools.

Verified against the official [`a2a-sdk`](https://pypi.org/project/a2a-sdk/) Python client (1.2.1): its 1.0 JSON-RPC transport and its 0.3 compatibility transport both resolve an EDDI Agent Card and send, stream, get and cancel tasks.

---

## Server — Exposing Agents via A2A

### Enable A2A for an Agent

Add A2A fields to your agent configuration:

```json
{
  "a2aEnabled": true,
  "description": "Customer support agent specializing in order tracking",
  "a2aSkills": ["order-tracking", "refund-processing"],
  "workflows": ["eddi://ai.labs.workflow/workflowstore/workflows/..."]
}
```

| Field | Type | Default | Description |
|---|---|---|---|
| `a2aEnabled` | boolean | `false` | Opt-in flag for A2A discovery |
| `description` | string | `"<product name> conversational AI agent"` (the product name is the white-label name, "EDDI" by default) | Human-readable description for the Agent Card |
| `a2aSkills` | string[] | `["chat"]` | Skills advertised in the Agent Card |

### Endpoints

| Method | Path | Description | Anonymous? |
|---|---|---|---|
| `GET` | `/.well-known/agent-card.json` | Default Agent Card (the first A2A-enabled agent an anonymous caller may use; `404` when there is none) — the A2A 0.3+/1.0 well-known path | Yes |
| `GET` | `/.well-known/agent.json` | The same card at the pre-0.3 path, kept for older peers | Yes |
| `GET` | `/a2a/agents/{agentId}/.well-known/agent-card.json` | Per-agent Agent Card where an SDK client given `/a2a/agents/{agentId}` as its base URL looks for it | Yes |
| `GET` | `/a2a/agents/{agentId}/agent.json` | Per-agent Agent Card (EDDI's original path) | Yes |
| `GET` | `/a2a/agents` | List the A2A-enabled agents the caller may use | **No** |
| `POST` | `/a2a/agents/{agentId}` | JSON-RPC 2.0 endpoint | **No** |
| `GET` | `/.well-known/capabilities?skill=…` | Capability discovery | Only with `eddi.a2a.capabilities.public=true` |
| `GET` | `/.well-known/capabilities/skills` | Registered skill names | Only with `eddi.a2a.capabilities.public=true` |

### Who can call them

On a deployment with `quarkus.oidc.tenant-enabled=false` — the shipped default —
no endpoint requires a token, so the column above says nothing there. It is still
not a promise that every row returns data: `eddi.a2a.enabled` and
`eddi.a2a.capabilities.public` are independent switches, and an endpoint whose
switch is off answers 404 whether or not a token was sent. With authentication
on, the column is the contract:

- **Agent Cards are anonymous by design.** A peer is handed a URL and fetches
  `{url}/agent.json` before it holds any credential for your deployment; EDDI's
  own client does exactly that, with `apiKey` optional. Reading a card needs the
  agent id, so it discloses one agent, not the roster. With
  [workspaces](workspaces.md) enforced, a card is shown only to callers who may use the
  agent: a **published** agent's card to anyone, any other card only to a peer whose
  credential has access. Everybody else gets the `404` an unknown id gets, so publish an
  agent that peers should discover without a credential, or configure the peer's `apiKey`.
  The default card at `/.well-known/agent-card.json` is always chosen for an anonymous
  caller, whoever asks. An agent that predates ownership counts as usable while
  `eddi.workspaces.legacy-visibility=shared`. Without enforcement nothing is filtered.
  When authentication is on,
  the card carries an `authentication` block naming the token endpoint for the
  JSON-RPC call that follows — see [The advertised token
  endpoint](#the-advertised-token-endpoint).
- **`GET /a2a/agents` requires authentication.** It enumerates the A2A-enabled
  agents the caller may use (with workspaces enforced, the same check
  `message/send` makes; otherwise all of them) — name, description, skills, URL — which no part of the protocol needs,
  and which is strictly more than the skill-name list gated behind
  `eddi.a2a.capabilities.public`.
- **The JSON-RPC endpoint requires authentication** and an EDDI role
  (`eddi-user` or above). Sending a message runs a conversation on your LLM
  budget.
- **Capability discovery follows its flag.** `eddi.a2a.capabilities.public` is the
  only *authentication* gate — no token is ever required or checked. It is not the
  only gate: `eddi.a2a.enabled` still has to be on, and with either off the two
  endpoints answer 404 to everyone. With both on they are anonymous, which is what
  "public" means there.

### The advertised token endpoint

`authentication.credentials` has to name a token endpoint the **peer** can
reach, which is not always the one EDDI uses: the Helm chart points
`quarkus.oidc.auth-server-url` at the in-cluster Keycloak Service and the auth
compose profile at `http://keycloak:8080`. Publishing either to an outside peer
dead-ends its discovery.

**Set `eddi.a2a.public-token-endpoint`** and that value is advertised verbatim.
It is the *endpoint*, not the issuer, because the path is the provider-specific
part — an issuer-shaped setting cannot express Okta's
`https://example.okta.com/oauth2/default/v1/token`.

Left empty, EDDI derives `<issuer>/protocol/openid-connect/token`, taking
`<issuer>` from:

1. **`eddi.keycloak.public.url`**, grafted onto the realm path from
   `quarkus.oidc.auth-server-url`. Both shipped authenticated deployments already
   set it — the Helm chart *requires* it, since the Manager SPA cannot start a
   login without it — so they advertise a reachable endpoint with no new
   configuration. Only the origin is taken from it; the realm path stays whatever
   EDDI is configured against, so the two cannot drift apart.
2. **`quarkus.oidc.auth-server-url`** unchanged — correct whenever EDDI and its
   peers reach the IdP by the same name, which is the externally hosted IdP case.

> **That derivation assumes Keycloak.** `/protocol/openid-connect/token` is
> Keycloak's path, and it is what every shipped authenticated deployment runs. On
> any other identity provider the derived value will be wrong, so set
> `eddi.a2a.public-token-endpoint` there. Resolving the endpoint through OIDC
> discovery (`<issuer>/.well-known/openid-configuration`) would remove the
> assumption rather than document it, and is the right follow-up — it is not done
> here because it turns rendering an anonymous card into an outbound HTTP call,
> which needs `OutboundHttp`, a cache and a failure policy of its own.

> **Implementation note.** `@PermitAll` on the JAX-RS method is only half of
> this. Quarkus evaluates the `quarkus.http.auth.permission.*` path policies
> *before* declarative RBAC, so an endpoint that is not also named in a `permit`
> entry in `application.properties` is claimed by the `/*` catch-all and answers
> 401 regardless of its annotation. The two halves are kept in step by
> `A2aEndpointPermissionsTest`; the status codes above are asserted against a
> real Keycloak in `ui/manager/e2e/auth/a2a-discovery.spec.ts`.

### JSON-RPC Methods

One endpoint, `POST /a2a/agents/{agentId}`, serves three dialects. The method
name decides the dialect, and the answer is written in the dialect it was asked
in — so an A2A 1.0 client, which parses results strictly, never sees a 0.3
field, and the reverse.

| Operation | A2A 1.0 (pinned) | A2A 0.3 | Pre-0.2 (deprecated) |
|---|---|---|---|
| Send a message, wait for the turn | `SendMessage` | `message/send` | `tasks/send` |
| Send and stream the turn (SSE) | `SendStreamingMessage` | `message/stream` | `tasks/sendSubscribe` |
| Read a task | `GetTask` | `tasks/get` | `tasks/get` |
| Cancel a task | `CancelTask` | `tasks/cancel` | `tasks/cancel` |
| List / resubscribe | `ListTasks`, `SubscribeToTask` → `-32004` UnsupportedOperation | `tasks/list`, `tasks/resubscribe` → `-32004` | — |
| Push notifications | → `-32003` PushNotificationNotSupported | → `-32003` | — |
| Extended Agent Card | `GetExtendedAgentCard` → `-32007` | `agent/getAuthenticatedExtendedCard` → `-32007` | — |

A 1.0 client sends `A2A-Version: 1.0`; an absent header is read as 0.3, as the
specification says, and a version that is neither 0.x nor 1.x is refused with
`-32009` VersionNotSupported.

**What differs between the dialects**

| | 1.0 | 0.3 | Pre-0.2 |
|---|---|---|---|
| Task state | `TASK_STATE_COMPLETED` | `completed` | `completed` |
| Status | object: `state`, `message`, `timestamp` | same | same (a bare enum up to 6.5) |
| Role | `ROLE_USER` / `ROLE_AGENT` | `user` / `agent` | `user` / `agent` |
| Text part | `{"text": "…"}` | `{"kind": "text", "text": "…"}` | `{"kind": "text", "type": "text", "text": "…"}` |
| Send result | `{"task": {…}}` | the task, `"kind": "task"` | the task |
| Return without waiting | `configuration.returnImmediately: true` | `configuration.blocking: false` | — |

A message may carry several text parts (joined with newlines) and data parts
(read as JSON). File parts are off by default: a message made only of file
parts is refused with `-32005` ContentTypeNotSupported, and the file parts of
any other message are ignored. See [File parts](#file-parts) for switching
them on.

### File parts

`eddi.a2a.files.inbound` decides what EDDI does with the file parts of an
inbound message:

| Value | Inline bytes | A part naming a URI |
|---|---|---|
| `off` (default) | ignored; a message of files alone → `-32005` | ignored; a message of files alone → `-32005` |
| `inline` | stored, handed to the turn | refused with `-32005` |
| `inline-and-uri` | stored, handed to the turn | fetched, stored, handed to the turn |

Both shapes are read in every dialect:

| | A2A 1.0 | A2A 0.3 / pre-0.2 |
|---|---|---|
| Inline bytes | `{"raw": "<base64>", "filename": "a.pdf", "mediaType": "application/pdf"}` | `{"kind": "file", "file": {"bytes": "<base64>", "name": "a.pdf", "mimeType": "application/pdf"}}` (pre-0.2: `"type": "file"`) |
| By URI | `{"url": "https://…", "filename": …, "mediaType": …}` | `{"kind": "file", "file": {"uri": "https://…", "name": …, "mimeType": …}}` |

A part must carry exactly one of the bytes and the URI. Base64 may use the
standard or the URL-safe alphabet. A message may also be files alone; the turn's
input text is then `(1 file attached, no message text)` (or `(N files …)`): the
engine records no user message for an empty input, and the files are handed to
the model on the turn's user message.

**Where the files go.** Each file is stored through the attachment store into
the **task's conversation**, as a REST upload would be, and the turn names it
as `attachment_N` in its input context. So the forwarder sends it to the model,
`readAttachment` can read it, and behavior rules see it, exactly as for any
other upload. The store's rules apply unchanged:

- the size limit, `eddi.attachments.max-size-bytes`;
- the MIME check by signature: a declared type the content does not match is
  refused, and with no declared type the content's signature decides;
- the per-conversation and per-user quotas, with the calling peer's principal
  as the user. A2A peers often share one key, and everything sent with that key
  counts against one per-user quota.

A file is owned by its conversation and nothing else. It is erased with the
conversation (and so by a GDPR erasure of the peer). It never reaches a
document library: an A2A principal is not a verified user, even when it
authenticated with the same id as a person. A conversation an A2A message
starts or continues is marked as a peer conversation, for good and in the
stored conversation: it is offered no library tool (one an A2A message starts
also recalls no library card),
and `POST /documentlibrary/documents` refuses its files (`409 A2A_CONVERSATION`),
also when the same user later continues it over REST. The mark is stored before
the message's files are and before its turn runs, so there is no moment at which
a peer's file is in the conversation and can be saved, and a cancelled turn
leaves the mark behind; a message refused after that leaves the conversation
marked. A turn of the same conversation that was already running when the mark
was set reads it again before each library read or save and before it delegates
to another agent. The mark is handed on: to the conversations
`converse_with_agent` and `create_sub_agent` start, and, for a discussion
`delegateToGroup` starts, to every member conversation and nested discussion.

**URIs.** Under `inline-and-uri`, the server fetches the URI the peer named.
That URI is chosen by a remote party, so the fetch goes through EDDI's outbound
client under the strict SSRF policy: an absolute `http`/`https` URI without
user info, no private, loopback, link-local or cloud-metadata address, checked
again on every redirect hop. The fetch sends no credentials and reads at most
`eddi.attachments.max-size-bytes`. A URI that cannot be fetched, for whatever
reason, is refused with one message that does not say why. A body over the
limit is refused with the limit named. Without a declared type, the response's
`Content-Type` is the declared one.

**Refusals.** The whole message is refused, and nothing is kept, when any of
its files is refused. No turn runs, no task is recorded, files already stored
for it are deleted, and a stream answers with a plain JSON-RPC error before its
first event:

| Why | Code |
|---|---|
| more than `eddi.a2a.files.max-per-message` file parts (default 5, never above `eddi.attachments.max-per-turn`) | `-32602` |
| a URI part under `inline` | `-32005` |
| a malformed part (both or neither of bytes and URI, not base64, a URI that is not absolute `http`/`https`) | `-32602` |
| over the size limit, a type the content does not match, a quota exhausted, a URI that could not be fetched | `-32602` |
| no attachment store on this deployment | `-32005` |
| the attachment store failed (nothing wrong with the message) | `-32603` |

Every check but the quota runs before a conversation is created: the count,
the part's shape, the base64, the URI fetch, the size and the type against the
signature. A quota is known only to the store, so it is checked as the files
are stored. If it refuses a message that opened a new context, the
conversation just started for it is ended.

When a context's conversation has ended, the task carries on in a fresh
conversation, and its files move there: each is deleted from the ended
conversation, then stored into the fresh one, so a peer at its quota can still
move them. The message's files are held in memory until they are stored, at
most `eddi.a2a.files.max-per-message` × `eddi.attachments.max-size-bytes`.
When the files were stored but the turn does not run — the conversation is
busy, awaiting an approval or ended, or the turn is refused before it starts
(a tenant quota, turn capacity, an undeployed agent) — the files are deleted
again, so a retried message does not store a second copy against the quotas.

A URI part is fetched by the server, before the turn and inside the request's
in-flight slot. The URIs of one message share
`eddi.a2a.files.fetch-budget-seconds` (default 30, never longer than
`eddi.a2a.task-timeout-seconds`): the budget is checked before each fetch, each
fetch gets at most what is left of it, and once it is spent the message is
refused with `-32602`, as is a fetch that is answered only after it.
Inline bytes also arrive inside the JSON body, so the request-body limit
(`eddi.http.limits.default-max-body-size`, raised automatically to fit one
base64-encoded attachment: about 27.7 MB with the defaults) bounds them first.

**The Agent Card.** With file parts on, the card's `defaultInputModes` add
`application/pdf`, `image/png`, `image/jpeg`, `image/gif` and `image/webp`, the
types the forwarder hands a model natively. With them off, the card is
unchanged (`text/plain`, `application/json`). Other types are still accepted
and stored, but a model only sees them through `readAttachment`.

The meter `eddi_a2a_files_total{direction="inbound"}` counts the files stored.

Identifiers the peer chooses — `contextId`, `taskId`, `messageId`, a legacy task
`id` — are at most 256 characters (`-32602` InvalidParams otherwise), and the
JSON-RPC `id` must be a number or a string of at most 256 characters (`-32600`
InvalidRequest otherwise). Both are echoed in every streamed event, so an
unbounded one would multiply the response by the number of chunks.

### Tasks, contexts and conversations

A **context is a conversation**, and a **task is one turn** in it. A message
that names no `contextId` opens a new conversation, and its id is the
`contextId` the peer gets back; a later message with that `contextId` continues
the same conversation. Task ids the server issues are
`<conversationId>_<random>`, and every turn carries its task id in the input
context (`{context.a2aTaskId}`, with `{context.a2aContextId}` next to it).

A message that names a `taskId` continues that task — in its conversation,
under its id. A task in a terminal state takes no further messages (`-32004`);
send a new message in the same context instead.

A pre-0.2 `tasks/send` keeps its old contract: the task id is the one the peer
chose (`params.id`), and no context is invented when the peer named none. If a
peer sends again under the same id while an earlier turn is still running, the
id belongs to the newer send: the earlier turn's outcome answers its own caller
but is not recorded over the newer task.

### Task states

A task's state is how **its own turn** ended — never what the conversation
last said.

| The turn… | Task state |
|---|---|
| finished normally (conversation `READY` or `ENDED`) | `completed`, the turn's output as the `response` artifact |
| failed (conversation `ERROR`) | `failed`, status message "The agent failed while processing the message." — no artifact, no internal detail |
| paused for a human approval (HITL, `AWAITING_HUMAN`) | `input-required`, the agent's pause announcement as the status message |
| was dropped because the conversation was paused (or became so while the message was queued) | `input-required` — the message was **not** processed; send it again once the approval is resolved |
| was dropped because the conversation was busy with another turn | `rejected` — the message was not processed |
| was cancelled (`CancelTask`, or a HITL approval cancelled) | `canceled` |
| is still running when a blocking send stops waiting (`eddi.a2a.task-timeout-seconds`) | `working` — poll `GetTask` |

A turn's output is returned only when it carries the task's own id, so a turn
that was dropped can no longer hand back the previous turn's answer (6.5 did).
`GetTask` on an `input-required` task reads the conversation again: once a
reviewer has approved and the resumed turn finished, the task reads
`completed` with the answer.

`CancelTask` stops the task's turn — a running turn at its next task boundary,
a HITL pause by cancelling the pending approval — **without ending the
conversation**, so the context stays usable. Cancelling a task that already
reached a terminal state answers `-32002` TaskNotCancelable. (Up to 6.5, a
cancel ended the whole conversation.)

A conversation runs one turn at a time, and cancelling stops the turn it is
running. So a task **queued behind another task's turn** in the same context is
answered `-32002` too — cancelling it then would stop its sibling instead. Once
the turn ahead has settled, the task can be cancelled. This queue is known per
node; a cancel that reaches a node which did not submit the turn cannot see it.

### Where tasks are remembered

Tasks and context bindings are kept behind `IA2ATaskStore`. The default
implementation keeps them in two bounded caches (`a2aTaskMapping`,
`a2aTaskMapping:context`): node-local on a single node, and backed by JetStream
KV buckets (`A2A_TASKS`, `A2A_CONTEXTS`) when `eddi.messaging.type=nats`, so a
task issued on one node is found on every other. Entries expire after
`eddi.a2a.task-ttl` (default 24h). A task EDDI issued is also found
**without** that store — after a restart, or on another node — because its id
names its conversation and its turn is tagged with it: `GetTask` then re-derives
the task from the conversation store, and a `contextId` EDDI issued resolves the
same way. Both are scoped to the calling peer: a conversation is only used when
the peer owns it. What does not survive a restart on a single node is a
peer-chosen id: a legacy `tasks/send` id, or a `contextId` the peer made up. A
clustered deployment needs no custom store: the NATS-backed default is shared.

### Streaming

`SendStreamingMessage` / `message/stream` answer with `text/event-stream`. Each
event is a JSON-RPC response carrying the request's `id`:

1. the task, `working`;
2. one `artifactUpdate` (0.3: `artifact-update`) per streamed token, appended to
   the `response` artifact;
3. the settled answer as a final `artifactUpdate` with `append: false`,
   `lastChunk: true` — it replaces the streamed preview, because the turn's
   output (after templating and any non-LLM output) is the result;
4. a `statusUpdate` (0.3: `status-update` with `final: true`) with the task's
   final state.

A turn that outlives the stream ends it on its last known state; poll `GetTask`
for the rest. While no event is due, the stream writes an SSE comment
(`: keepalive`) every 15 seconds so a proxy does not drop an idle connection;
SSE clients ignore comment lines.

### The in-flight bound

At most `eddi.a2a.max-concurrent-requests` (default `64`) A2A turns run at once,
across all peers and agents. A send or stream beyond that is refused **before
any conversation is started** with HTTP `503`, `Retry-After: 1` and a JSON-RPC
error body (`-32603`, "Server busy: too many concurrent A2A requests. Retry
shortly."). `GetTask` and `CancelTask` are never refused.

A slot is held for the turn, not the HTTP request: a `returnImmediately` send, a
stream and a blocking send that stopped waiting keep it until the turn settles.
Every slot is released at the latest `task-timeout + 30 s` after it was taken,
so a turn that never reports back cannot leak one; a normal release cancels that
timer. A cancelled turn keeps its
slot until it actually stops (an in-flight LLM call is not interrupted).

The same number bounds the open `message/stream` responses of a node, which
also count against `eddi.streaming.max-concurrent-streams`. A stream writes
through a blocking response body, so a peer that stops reading keeps its stream
(and a thread) after its turn settled and gave its in-flight slot back, until the
HTTP idle timeout (`quarkus.http.idle-timeout`) closes the connection. Such
streams can therefore hold at most that many places, never the node's whole
stream capacity; one more stream is refused with `503` and a `Retry-After` of 3
to 8 seconds.

Metrics: `eddi_a2a_requests_total{method,dialect,outcome}` (`outcome=busy` counts
refusals), `eddi_a2a_tasks_total{state}` and the gauge `eddi_a2a_in_flight` — see
[Metrics](metrics.md).

### Compatibility and deprecations

- **`tasks/send` is deprecated** and still served. Its result is now the 0.3
  task shape — `status` is an object, every part carries `kind` as well as the
  old `type` — so a client that read `status` as a string must read
  `status.state`. EDDI's own client up to 6.5 only reads the artifacts and is
  unaffected.
- **`/.well-known/agent.json` and `{agent}/agent.json` are kept** next to the
  current `agent-card.json` paths.
- **The Agent Card** carries both the 1.0 fields (`supportedInterfaces`,
  `securitySchemes`/`securityRequirements` in the 1.0 shape) and the 0.3
  connection fields (`url`, `protocolVersion: "0.3.0"`, `preferredTransport`),
  plus EDDI's old `authentication` block. `version` is the EDDI version;
  `capabilities.streaming` is now `true`.
- **Removed:** the card's `stateTransitionHistory` capability (EDDI never
  provided a transition history).

### Example: Send a Message (A2A 1.0)

```json
{
  "jsonrpc": "2.0",
  "method": "SendMessage",
  "id": "req-1",
  "params": {
    "message": {
      "messageId": "msg-1",
      "role": "ROLE_USER",
      "parts": [{ "text": "Track order #12345" }]
    }
  }
}
```

```json
{
  "jsonrpc": "2.0",
  "id": "req-1",
  "result": {
    "task": {
      "id": "6ac0e0cf04e6a965aec9c8ed_3b94b74432f042cf",
      "contextId": "6ac0e0cf04e6a965aec9c8ed",
      "status": { "state": "TASK_STATE_COMPLETED", "timestamp": "2026-10-03T11:02:39.519Z" },
      "artifacts": [{ "artifactId": "response", "name": "response", "parts": [{ "text": "Order #12345 shipped yesterday." }] }]
    }
  }
}
```

The same call in the 0.3 dialect is `"method": "message/send"` with
`"role": "user"` and `"parts": [{"kind": "text", "text": "…"}]`; the deprecated
form is `"method": "tasks/send"` with `"params": {"id": "task-1", "message": {…}}`.

### Configuration Properties

| Property | Default | Description |
|---|---|---|
| `eddi.a2a.enabled` | `true` | Master toggle for all A2A endpoints |
| `eddi.a2a.base-url` | `http://localhost:7070` | Base URL used in Agent Card URLs |
| `eddi.a2a.public-token-endpoint` | *(derived)* | The token endpoint advertised in Agent Cards — see [The advertised token endpoint](#the-advertised-token-endpoint) |
| `eddi.a2a.capabilities.public` | `false` | Whether `/.well-known/capabilities` and `/.well-known/capabilities/skills` are served at all — see [Who can call them](#who-can-call-them) |
| `eddi.a2a.max-concurrent-requests` | `64` | How many A2A turns may run at once — see [The in-flight bound](#the-in-flight-bound) |
| `eddi.a2a.task-ttl` | `24h` | How long a task/context mapping is kept (shared bucket in NATS mode) |
| `eddi.a2a.task-timeout-seconds` | `systemRuntime.agentTimeoutInSeconds` | How long a blocking send waits for its turn before answering `working` |
| `eddi.a2a.tool-description.max-chars` | `1024` | Client side: a peer's skill descriptions are directive-redacted and cut to this length before they reach the model, as for [MCP tools](mcp-client.md#what-is-governed) |
| `eddi.a2a.tool-schema.max-bytes` / `eddi.a2a.tool-schema.max-bytes-per-agent` | `32768` / `524288` | Client side: the serialised parameter-schema bound per tool and per peer; each redaction, truncation or drop is counted in `eddi_a2a_tool_schema_governed_total` |

While `eddi.a2a.enabled=false`, the card and capability endpoints answer `404`,
`GET /a2a/agents` answers `200` with an empty list, and the JSON-RPC endpoint
answers HTTP `200` with a JSON-RPC "method not found" error (`-32601`, "A2A is
disabled") — not a `404`, because a JSON-RPC client reads errors from the body.

---

## Client — Consuming Remote A2A Agents as Tools

Configure remote A2A agents in your LLM task configuration. They are discovered and merged into the tool-calling loop alongside built-in, MCP, and httpcall tools.

### LLM Task Configuration

```json
{
  "systemMessage": "You are an orchestrator agent...",
  "a2aAgents": [
    {
      "url": "https://remote-eddi.example.com/a2a/agents/support-agent",
      "name": "support-agent",
      "apiKey": "${vault:remote-agent-key}",
      "timeoutMs": 30000,
      "skillsFilter": ["order-tracking"]
    }
  ]
}
```

| Field | Type | Default | Description |
|---|---|---|---|
| `url` | string | *required* | Base URL of the remote A2A agent |
| `name` | string | from Agent Card | Display name (used in tool naming). A blank `name` counts as unset |
| `apiKey` | string | — | A `${vault:...}` or `${connection:...}` reference, to prevent secret leakage. A raw key still works but logs a warning |
| `timeoutMs` | long | `30000` | Timeout for A2A operations |
| `skillsFilter` | string[] | all skills | Only expose specific skills (by id or name) |
| `files` | object | `null` (no files) | Whether the conversation's files may be sent to this peer — see [Sending files to a peer](#sending-files-to-a-peer) |

> **⚠️ Security:** Always use vault references (`${vault:my-key}`) for API keys. Raw keys trigger a runtime warning and risk leakage in configuration exports. See [Secrets Vault](secrets-vault.md).

### How It Works

1. **Discovery:** `A2AToolProviderManager` fetches the Agent Card from `{url}/agent.json`, then `{url}/.well-known/agent-card.json`, then `{url}/.well-known/agent.json` — the first that answers wins. A `url` ending in `.json` is fetched as the card itself.
2. **Dialect:** read off the card. A JSON-RPC interface at protocol version `1.x` in `supportedInterfaces` → A2A 1.0 (`SendMessage`, header `A2A-Version: 1.0`); a `0.x` `protocolVersion` → 0.3 (`message/send`); neither — a stock EDDI up to 6.5, or any pre-0.2 peer — → the legacy `tasks/send`.
3. **Endpoint:** the configured `url`. A card is authored by the peer and is not allowed to redirect the call (or change what a HITL approval fingerprint pins); only when `url` names the card document itself is the card's interface URL used — and then only if it is on the same origin (scheme, host, port) as the card, because the configured credential is sent to that endpoint. A card naming another origin is refused. The URL is validated like any other target.
4. **Mapping:** Each skill becomes a `ToolSpecification` with a `message` parameter
5. **Execution:** When the LLM calls the tool, one send is made in the peer's dialect. The result is read in any of the three shapes. A task that did not complete reaches the model as such — `Error: A2A agent task failed: …`, `… needs more input: …`, `… needs authentication`, `… is still working …` — never as an answer. A task that is still working or waits for something is not a failed call, but it is not cached either: the next call asks the peer again. Every failure of the call (an HTTP status other than 200, a JSON-RPC error, an unreadable or oversized response, a failed task) starts with `Error`, counts as a failed call and is not cached. Its [`toolQuotas`](langchain.md#per-subject-tool-quotas-toolquotas) count is given back only when nothing was sent. The peer's own wording does not change that: a reply that reads like EDDI's "not executed" reaches the model as `The remote tool answered: …` and counts as a call that ran.
6. **Caching:** Agent Cards are cached for 5 minutes to avoid redundant fetches, per `url` and `apiKey`: a card fetched with one credential — which may list skills the peer shows only to that caller — is never served to a config with another credential or none. Configs naming the same `apiKey` reference share a card. For a `${connection:…}` apiKey the key also carries the binding of the connection document the fetch's credential was resolved from (what it names, after `${vars:…}` expansion), so a rebound connection is another key. The card's tools are handed out only when the asking agent's grant was checked against that same binding and under the same vault revisions of the secrets behind it: the grant check is made between two reads of those revisions, and a card is matched against the revisions both reads agree on. If the connection is rebound while the card is fetched, the card is used for nothing and cached nowhere: no revision of the new binding's secrets was read before its request, and one read after it could name a later revision than the credential sent. The grant is read again and the peer is skipped for that turn; the next discovery checks and fetches the new binding. A cached card is also used only while the vault secrets behind its binding keep the revision the card was fetched with: a secret replaced under the same reference refetches the card, while a grant-only edit keeps it. A card is cached only when its request carried the binding checked and the secrets behind it have the same revisions after the fetch as the grant check read before it; a secret replaced during the fetch leaves the card uncached and its tools withheld for that turn. That holds when this node missed the invalidation of the replaced value too: the refetch resolves the credential outside agent grants, and the secret cache releases a value on that path, as on every other, only while it was read from the revision this node knows as current, so the refetch reads and sends the new value rather than the one still cached. One exception: when the secret's current revision cannot be read at all (a vault outage with nothing cached about it), the cached value is still served rather than the reference failing; the revisions cannot be read for the grant check either, so for an agent whose grant is checked the peer contributes no tools on that turn and nothing is fetched. Withholding a card for its revisions applies under `eddi.vault.grant-enforcement=enforce` only: under `warn` the grant refuses nothing, and neither does this.
7. **Refused calls:** a task call whose credential is refused for the calling agent (a grant narrowed since the tools were assembled, a connection rebound) is not sent. It fails as a tool error the model reads (`Error: the A2A agent could not be called: …`) and is never cached as the tool's answer. A tool opted into result caching (`toolCacheScopes`) is answered from the cache only while the calling agent's grant still admits it: the grant is read before the cache is consulted, so a success cached before a revocation is not served after it, and results are kept apart by the credential binding the grant was checked for and by the revision of each vault secret behind it (a direct `${vault:…}` key or a `${connection:…}` one alike), so a peer rebound to another credential, or whose secret was replaced under the same reference, is not answered with the old one's result; a revision that cannot be read bypasses the cache for that call. Agent-card discovery sends the credential of the connection document the grant was checked on, or nothing: a connection rebound in between is refused before the card request is sent. A card fetched over the network has its tools handed out only after the agent's grant is read again; a card served from the cache does not need that second read.

### Sending files to a peer

A file sent to a peer leaves the deployment, so it is an **egress decision**, and it is off unless three things are true:

1. **The designer opts in, per peer**, with a `files` block:

   ```json
   {
     "url": "https://partner.example.com/a2a/agents/reviewer",
     "apiKey": "${vault:partner-key}",
     "files": { "allow": true, "mimeTypes": ["application/pdf", "image/png"], "maxBytesPerCall": 5242880 }
   }
   ```

   | Field | Default | Meaning |
   |---|---|---|
   | `allow` | `false` | Whether this peer's tools may carry files at all |
   | `mimeTypes` | empty: any type | The media types that may be sent; exact types such as `application/pdf`, no wildcards. Empty or absent allows every type the attachment store accepted |
   | `maxBytesPerCall` | the operator bound | Most bytes one call may carry, all its files together. May only **lower** `eddi.a2a.files.outbound.max-bytes-per-call` (10 MB): a higher value is refused at save with the bound named; a stored one that is higher (an import, or a bound tightened later) is clamped with one warning |

2. **The agent has a tool-approval gate.** The **effective** tool-approval config — the agent-level `toolApprovals` combined with the task's, exactly as the tool loop combines them — must have a non-empty `requireApproval`. Without one there is nobody to ask, and the `attachments` argument is simply **not offered**: the tool schema is exactly what it is without `files`. See [HITL — mandatory approvals](hitl.md#mandatory-approvals).
3. **A human approves every call that carries a file.** The peer's skill tools gain an optional `attachments` argument — names of the conversation's files, exactly as they are listed to the model. Every call whose `attachments` is non-empty **pauses** for an approval (reason code `file-egress`, any approver the agent's HITL config admits). This pause is mandatory: an `exempt` pattern naming the tool, an empty `requireApproval` on the task, a timeout policy and earned autonomy cannot switch it off. The approver sees a server-written line ("Sends 1 file of this conversation out of this deployment to the A2A agent at partner.example.com") next to the call.

After the approval, `EgressGate` decides each file and sends **nothing** if it refuses any of them:

- the name must be a file's **exact** display name in the conversation's listing — not a listing number, which can point at another file by the time the call is approved;
- **whole files only** — an uploaded file or a stored view of one (an extracted image, say). A page range (`report.pdf#p4-9`, a unit) is refused: this release has no page-range slice builder for outbound files, and a part is never widened to the whole file;
- the file's root must not be **withheld** in the conversation (a file of a turn an input guardrail refused) and must be readable by it. When the attachment store cannot say which files are withheld, every file of the call is refused, with a request to try again;
- the root's **owner** decides whose file it is: the conversation itself, or the conversation's own user (another conversation of theirs, their library) — the latter only when that user was authenticated, not self-asserted. A file **another user** owns — granted to this conversation by a group with a HUMAN member, for instance — never leaves. A **team** file leaves only when the team allows external sharing (`allowExternalShare`); until the team library ships that setting, every team file is refused. All of this is evaluated on the **root**, so an image or a slice of a team document is a team document;
- the peer's `mimeTypes`, at most `eddi.attachments.max-per-turn` files (5) and the byte cap, for all files of the call together.

A call that carries files is sent only to an **`https://`** peer: file bytes and the peer's credential never cross the network in the clear, and a call to an `http://` peer is refused before anything is sent. `eddi.a2a.files.outbound.allow-cleartext=true` lifts this for a local or test peer.

A file is always sent as **inline bytes** (base64) — never a URL: a 1.0 peer gets `{"raw", "filename", "mediaType"}`, a 0.3 peer `{"kind": "file", "file": {"name", "mimeType", "bytes"}}`, the shapes the [server side reads](#file-parts). A peer reached in the **pre-0.2** dialect is offered no `attachments` argument, and a file-carrying call to it is refused: that dialect carries no files from EDDI. A tool that takes no files refuses a call that passes `attachments` anyway, rather than delivering the message without them.

Each egress is written to the conversation's **audit ledger** (`taskId` `attachment.egress`): the destination (the peer's URL without query), each file's media type and size, and who approved it (`approvedBy`, `onBehalfOf`, `actingAs`) — never a file name, storage reference or byte. Files sent are counted in `eddi_a2a_files_total{direction="outbound"}`.

> **What this does not cover.** The approval and `allowExternalShare` govern **file arguments**. An agent that can read a document can still put its *text* into any outbound tool it holds — this peer's `message`, an httpcall, an MCP tool. That is controlled by which tools the designer gives such an agent and by the ordinary tool approvals.

### Tool Naming

Tools are named `{agentName}_{skillId}`, sanitized to `[a-z0-9_]`. Example: `support_agent_order_tracking`. A card without skills gives one tool named `{agentName}`.

- **At most 64 characters**, the limit OpenAI, Anthropic and Gemini put on a tool name. A longer name is cut and ends in a short hash of the whole name, so two long skill ids that share a prefix stay two tools.
- **Never empty.** A name that sanitizing leaves empty — one written in a script other than Latin, such as `検索エージェント` — becomes `a2a_<hash>` (a skill id: `skill_<hash>`), so two such agents get different tool names. Set an ASCII `name` on the agent config to choose a readable one.

---

> **Network safety:** a peer `url` is an outbound URL chosen by the agent's author. SSRF validation (`eddi.security.ssrf-protection.enabled`) is **off by default**; the cloud metadata endpoints are refused either way. With it on, an in-cluster peer stays reachable when its `host` or `host:port` is on `eddi.security.ssrf-protection.allowed-hosts`, the list httpCalls honour. See [security.md](security.md).

## Architecture

```
┌─────────────────────────────────────────────────────────┐
│  EDDI Instance A (Server)                               │
│                                                         │
│  AgentConfiguration ─→ AgentCardService ─→ Agent Card   │
│  RestA2AEndpoint ←── JSON-RPC ←── A2ATaskHandler        │
│                                    ↓                    │
│                            ConversationService.say()    │
└─────────────────────────────────────────────────────────┘
          ▲                           │
          │  GET agent card           │  POST SendMessage
          │  (discovery)              │  (execution)
          │                           ▼
┌─────────────────────────────────────────────────────────┐
│  EDDI Instance B (Client)                               │
│                                                         │
│  LlmConfiguration.Task.a2aAgents[]                      │
│            ↓                                            │
│  A2AToolProviderManager ─→ ToolSpecification            │
│            ↓                                            │
│  AgentOrchestrator (merged with MCP + httpcall tools)   │
└─────────────────────────────────────────────────────────┘
```

## Key Files

| File | Purpose |
|---|---|
| `engine/a2a/A2AModels.java` | Protocol records (Agent Card, JSON-RPC, Task), dialect-neutral |
| `engine/a2a/A2AWireFormat.java` | Reads requests and writes results in each dialect (1.0, 0.3, legacy) |
| `engine/a2a/AgentCardService.java` | Generates Agent Cards from agent configs |
| `engine/a2a/A2ATaskHandler.java` | Runs tasks as conversation turns; maps conversation state to task state |
| `engine/a2a/A2AInboundFiles.java` | Stores inbound file parts into the task's conversation; fetches URI parts SSRF-checked |
| `engine/a2a/IA2ATaskStore.java`, `CachedA2ATaskStore.java` | Where tasks and contexts are remembered (default: node-local cache) |
| `engine/a2a/A2AInFlightLimiter.java` | The in-flight bound |
| `engine/a2a/RestA2AEndpoint.java` | JAX-RS endpoints |
| `modules/llm/impl/A2AToolProviderManager.java` | Client-side discovery and tool execution |
| `modules/llm/model/LlmConfiguration.java` | `A2AAgentConfig` configuration model |
| `configs/agents/model/AgentConfiguration.java` | `a2aEnabled`, `a2aSkills`, `description` |
