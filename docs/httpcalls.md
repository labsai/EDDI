# HttpCalls

## Overview

**HttpCalls** enable EDDI agents to integrate with external REST APIs, making EDDI a powerful orchestration layer that can combine conversational AI with traditional backend services. This is how agents can fetch real-time data, authenticate users, store information in external systems, or trigger business workflows.

### Role in the Lifecycle

HttpCalls are lifecycle tasks that execute during the agent's processing pipeline:

```
User Input → Parser → Behavior Rules → HttpCalls → Output Generation
```

Typically, Behavior Rules decide **when** to make an API call by emitting an action such as `get_weather` (any string; by convention it names the call), and the HttpCalls extension defines **how** to make that call: a call runs when its own `actions` list contains an action the rules emitted.

### Common Use Cases

- **Fetching external data**: Weather, stock prices, product information, etc.
- **Authentication**: OAuth flows, token validation, user verification
- **CRM Integration**: Creating tickets, updating customer records, searching databases
- **Business workflows**: Processing payments, sending notifications, triggering events
- **Multi-step APIs**: First call gets auth token, second call uses it to access protected resources
- **Analytics**: Sending conversation data to external analytics platforms
- **Self-modification**: The Platform Operator calls EDDI's own API to create other agents, through configs generated from EDDI's OpenAPI spec by `McpApiToolBuilder`. Those are the same documents this page describes: the store and URI call them `apicalls`, the workflow step and file extension say `httpcalls` (see [Agent Config Authoring](agent-config-authoring.md#zip-structure-for-agent-import))

### Key Features

- **Template-based**: Use conversation memory in URLs, headers, and body (e.g., `{context.userName}`)
- **Response handling**: Save JSON responses to memory for use in outputs or subsequent calls
- **Chaining**: One HttpCall's response can be used in another HttpCall
- **Quick reply generation**: Automatically create quick reply buttons from API response arrays
- **Property extraction**: Extract specific values from responses and save them to conversation memory
- **Batch requests**: Make multiple API calls by iterating over an array (requires `"fireAndForget": true`)
- **Fire and forget**: Optional asynchronous calls that don't wait for a response
- **Caller identity**: Call an API *as the signed-in user* with `${caller:token}` — see [Calling as the signed-in user](#calling-as-the-signed-in-user)
- **Per-turn credentials**: Send the token a client supplied as secret context with `${context:<key>}` — see [Per-turn credentials from secret context](#per-turn-credentials-from-secret-context)

## Calling as the signed-in user

*Since 6.2.0.*

A header can reference the authenticated caller, so the agent calls an API with
**that user's** credentials rather than one static credential baked into the
config:

| Reference | Resolves to |
| --------- | ----------- |
| `${caller:token}` | The caller's raw bearer token |
| `${caller:userId}` | The caller's principal name (not a secret) |

```json
"headers": {
  "Authorization": "Bearer ${caller:token}"
}
```

This matters most when the API being called is **EDDI's own**. A static
credential is the wrong shape there: an OIDC token expires within the hour,
cannot be least-privilege, and collapses every action to a single synthetic
principal in the audit trail. With `${caller:token}`, authorization stays EDDI's
normal per-endpoint enforcement and the audit trail names a real person. This is
what the EDDI-Manager Platform Operator uses.

### Rules

Resolution is deliberately narrow, and each rule fails the call loudly rather
than degrading quietly:

- **Same origin, or EDDI itself.** The token is released only when the call
  targets the exact `scheme://host:port` the caller addressed, or this
  deployment's own address. The caller's origin is read from the inbound request;
  the deployment's own address comes from deployment configuration alone —
  `eddi.self.base-url`, otherwise `http://127.0.0.1:${quarkus.http.port}` (or the
  `quarkus.http.host` address, when the listener binds one specific address, loopback ones such as `127.0.0.5` or `::1` included, so `127.0.0.1` is therefore not this process) — never
  from an agent config or a request header. So a config naming a third-party host
  cannot exfiltrate a user's token, and no allow-list is needed for this to be safe
  by default. With `quarkus.http.port=0` (a random port) and no
  `eddi.self.base-url`, the self address is *unresolved*: nothing is derived, and
  the token is released to the caller's origin only — set `eddi.self.base-url` or
  a fixed port for the self release to apply.

  The second half exists for the Platform Operator, whose tools must call EDDI at
  an address the *server* can reach, which behind a tunnel, a port mapping or a
  reverse proxy is not the address the browser used. Be aware of what it means:
  the self address bypasses whatever sits in front of EDDI, so any agent that
  targets it with `${caller:token}` reaches exactly what EDDI's own authorization
  allows that user, not what the proxy would also permit. If a deployment relies
  on its proxy for path or network restrictions on EDDI's API, set
  `eddi.caller-identity.self-release.enabled=false`. A turn whose caller origin
  could not be captured never gets the self release.

  With `eddi.security.ssrf-protection.enabled=true`, the loopback default is
  refused (loopback is exactly what that protection blocks; httpcalls have no
  self exception), and an httpcall naming it literally fails to deploy. Such a
  deployment either lists the self host in
  `eddi.security.ssrf-protection.allowed-hosts` (`127.0.0.1:7070`), or sets
  `eddi.self.base-url` to an address the server can reach *and* that passes the
  full SSRF target policy — which also rejects private and link-local
  addresses, so an in-cluster service name that resolves to a private IP must be
  listed as well. `eddi.self.base-url` must be a bare
  `scheme://host[:port]`; a value with a path, query, fragment or credentials is
  ignored (logged at ERROR). A plain-`http` value naming a non-loopback host is
  accepted but logged at WARN, since the caller's token would cross the network
  unencrypted unless a mesh or network layer protects it.
- **Headers only.** `${caller:token}` in a query parameter, request body or
  request path is rejected. Tokens in URLs leak through access logs, proxies and
  browser history, and nothing outside a header is substituted anyway — a
  reference there would travel to the API as literal text. `${caller:userId}`
  may be used in headers and query parameters.
- **Authenticated turns only.** The identity comes from the request that drove
  the turn, so scheduled jobs and triggers cannot satisfy `${caller:token}`.
- **Not in a shared group discussion.** Where other people than the starter take
  part, `${caller:token}` is refused; `${caller:userId}` still resolves. See
  [Group Conversations](group-conversations.md#discussions-other-people-take-part-in).
- **Fails closed.** An unsatisfiable reference raises an error instead of
  resolving to an empty string, which would send `Bearer ` and surface later as
  a confusing `401`.

The resolved token is never written to conversation memory: authorization
headers are scrubbed before the request is recorded.

Set `eddi.caller-identity.enabled=false` to forbid the feature outright.

### Who may write `${caller:token}`

The rules above say *where* the token may go. They do not say *whose* token it
is: always that of whoever is chatting, never that of whoever wrote the config.
So a call written by one person runs with the privileges of another. An editor
could save a call to `http://127.0.0.1:7070/administration/…` with
`Bearer ${caller:token}`, fire it on `CONVERSATION_START`, and have the next
administrator who opens that agent run an admin-only endpoint with their own
token — the same-origin rule allows it, because EDDI's own address is an allowed
target.

That is why, with authorization on, only `eddi.caller-identity.author-roles`
(default `eddi-admin`) may **save** a configuration containing
`${caller:token}`. Create, update, patch and duplicate of httpcalls, mcpcalls and
LLM configs are checked, and so are the httpcalls, mcpcalls and LLM configs an
import or sync writes; anyone else gets **403** naming the property (an upgrade
or sync reports it as that resource failing). A merge import is also refused
when it would replace an existing version that carries the reference, because
its rollback could not write that version back. The check covers the whole document, so an
editor can neither add the reference nor edit a call that already carries it.
`${caller:userId}` is a name, not a credential, and stays open to editors.

#### Who may assemble around it

Restricting the document that holds the reference is not enough: it only runs
inside a workflow, and the workflow inside an agent. An editor who cannot save
`Bearer ${caller:token}` could still write a workflow whose first step is an
administrator's caller-token call and whose second step sends the response to a
server the editor controls, wrap it in an agent, and wait for an administrator to
chat. Whoever decides what runs around the call decides where its answer goes.
So the same roles are required to **assemble** such a chain, checked twice:

- **When a workflow or an agent is written.** A caller without an author role
  gets **403** naming the configuration and `eddi.caller-identity.author-roles`
  when they create or update a workflow that references an httpcalls, mcpcalls,
  LLM (or any other) configuration containing `${caller:token}`, or an agent one
  of whose workflows does. The check sits in the workflow and agent stores, below
  every path that writes one: REST create, update, duplicate and
  `updateResourceUri`, `POST /agentstore/agents/{id}/cascade`, setup-api, import,
  sync, the upgrade executor and the MCP admin tools. There is no exemption for
  a reference the previous version already had: re-saving an administrator's
  workflow with one extra step is the attack. A merge import is refused up front
  when it would replace such a workflow or agent, because its rollback could not
  write it back.
- **When the token is released.** Every agent and workflow version records
  whether an author wrote it (`callerTokenAuthor: true` or `false`, set by the
  store from the identity of the request that saved it; a value in the request
  body is ignored, and so is one in an imported or synced document). The token is sent
  only from a turn whose **agent version**, whose running **workflow version**,
  and every other workflow of that agent version that runs a `${caller:token}`
  configuration all carry that mark — an LLM step's tools come from all of the
  agent's workflows, so the call can be configured in one workflow and run from
  another. Otherwise the call fails with a message naming the version and the
  property. Generating or revoking a signing key writes a new agent version that
  differs only in its identity; it keeps the previous version's mark, or its
  absence, because rotating a key assembles nothing. The agent cascade
  (`POST /agentstore/agents/{id}/cascade`, MCP `apply_agent_changes`) is treated
  the same way: it only moves a workflow step and the agent to other versions,
  so the workflow and agent versions it writes keep the mark of the versions
  they replace and never get a higher one, whoever runs it (`false` when the
  caller holds no author role). **A cascade never vouches for a chain; only a
  save of the workflow and of the agent themselves does.** Exports keep the field as
  information; every import and sync ignores it. "Last written by" means the writer of the exact
  version that runs: versions are immutable and references pin them, so an
  editor's later version is a different version with no mark, and an agent
  pinning an older workflow version keeps that version's mark.

The same holds one level out, where an agent's answer goes to **another agent**:

- **Groups.** A group decides where its members' answers go: the moderator and
  every later speaker read the transcript. So saving a group whose member,
  moderator or enabled facilitator is an agent that runs a `${caller:token}`
  configuration (directly, or through a nested group) needs the author roles
  too. A member turn of a group runs with the chatting user's token and
  caller-supplied connection credentials **withheld** unless an author saved
  the group's current version *and* every agent it seats (members, moderator,
  a facilitator that is enabled, the seats of nested groups, and agents that
  joined the discussion at runtime) is author-written in its current version
  **and in every deployed version**: the member that speaks is a deployed
  version, which need not be the current one. A facilitator that is switched
  off is never consulted and holds no seat. A group names its members by id, so
  it cannot vouch for an editor's member edited after the group was saved.
  **A discussion that is running keeps the group version it started with**, so
  that version is judged as well: a discussion started on a version no author
  saved stays withheld to its end, whatever is saved meanwhile, and the
  re-saved group takes effect with the next discussion (or the next time a
  paused one is resumed). A group that can no longer be found (deleted while
  its discussion runs) withholds too. That covers speakers, nested groups and
  the engine's own judge, facilitator and vote turns. A decision sent straight
  to a paused member's conversation is judged like that member's turn, and
  runs withheld whenever its discussion cannot be established: not stored, not
  listing the conversation, or running on another node.
- **An agent calling an agent.** A conversation started or continued from
  inside another agent's pipeline carries the caller's credentials only when
  that calling chain was assembled by an author.

**What a withheld turn loses**: everything that would act with the chatting
user's credentials. Its `${caller:token}` calls and its `CALLER_SUPPLIED`
connections fail with a message saying the credentials were withheld and why,
and tools that call EDDI back over the loopback (creating a sub-agent, for
example) go out unauthenticated, which a deployment with authorization on
answers with 401. `${caller:userId}` still works. Each discussion that runs
withheld is logged once at INFO, and at startup a `[CALLER-TOKEN]` warning names
every group whose member turns run withheld, each with what blocks it.

##### Restoring credentials to a group

Re-saving a group and the agents it seats, and deploying the new agent
versions, is **not** enough when an older version of a seated agent is still
deployed: deploying a version does not undeploy the one before it, and the
group is judged by every deployed version of every seat, in every
environment. Until that version is retired the group stays withheld, although
every save and deployment succeeded.

1. **Find what blocks the group.** The startup warning lists each withheld
   group with its blockers, for example
   `agent 5aaf98e19f7dd421ac3c7de9 version 3 (deployed) was saved before the upgrade`.
   `GET /administration/{environment}/deploymentstatus` lists what is deployed
   in an environment; check `production` and `test`.
2. **Decide what happens to the conversations on that version.** Undeploying
   it does not end a conversation that another deployed version of the same
   compatibility generation can serve (save the agent with `?compatible=true`
   to keep the generation); it moves there on its next turn. Any other
   conversation makes the undeploy answer `409` until you end it
   (`endAllActiveConversations=true`) or move it — see
   [Running conversations and new agent versions](deployment-management-of-agents.md#running-conversations-and-new-agent-versions).
3. **Undeploy the blocking version**:
   `POST /administration/{environment}/undeploy/{agentId}?version=3`. The
   agent's schedules stay enabled as long as another version of it is deployed
   in that environment; they are disabled only when the last one goes.
4. **Verify with a new discussion.** A discussion that was already running
   keeps the group version it started with. Start a new one and check that a
   member's `${caller:token}` call goes out, and that no
   `member turns run without the caller's token` line is logged for it. After
   the next restart the warning no longer names the group.

A version saved **before this check existed carries no mark** at all (every
version saved since carries `true` or `false`; a cascade or a key rotation over
an unmarked version leaves it unmarked), so an existing caller-token
agent, the Platform Operator included, stops sending the token until an
administrator saves its agent and workflow again (a save without changes is
enough — `PUT` the workflow, then the agent pointing at the new workflow
version, or save both in the Manager's editors; a cascade does not count —
then redeploy the new agent version) or upgrades the operator from the
Manager. That is deliberate: nothing recorded who wrote those versions, and an
editor may have. So **look before you re-save**: saving vouches for everything
the agent and its workflows run. An editor's chain re-saved unread by an
administrator sends the next administrator's data wherever the editor's steps
point, exactly as before the fix. Check every call in every workflow of the agent
and where each one sends its data.

A conversation that is already running stays on the version it runs unless the
agent save is declared compatible (`?compatible=true`), so declare it compatible
or start new conversations. At startup EDDI logs a warning naming every agent
whose current version will release nothing for this reason (an older version
still deployed is not named).

An operator who knows that no editor ever assembled a caller-token chain can
accept the older versions deliberately with
`eddi.caller-identity.grandfather-pre-upgrade-versions=true`: a version **with
no mark** then counts as written by an author. The switch goes by the stored
mark, not by the date a version was saved. An ordinary save always records
`true` or `false`, so the switch never vouches for an edit of a workflow or an
agent. But a version written *after* the upgrade can still be without a mark:
an administrator's agent cascade and a signing-key rotation carry the mark of
the version they replace forward, an absent one included, and the switch
accepts such a version too. So the upgrade date is not a boundary: a cascade
can move an unmarked workflow onto a newer version of a configuration it
references, edited after the upgrade, and the chain is still accepted. What the
switch leaves open is exactly the attack above for any chain that already existed: an
editor's workflow or agent around an administrator's call, saved before the
upgrade, releases the token of whoever chats with it again. **Downgrades count as
"before":** a version saved while the deployment ran an older release (rolled
back, then upgraded again) carries no mark either, so the switch accepts it too.
If the deployment was ever rolled back, leave the switch off, or check what was
saved during that window first.

The token is released only to a `${caller:token}` written **in the header
itself**. A header whose `${vars:…}` or `${vault:…}` value resolves to the
reference fails the call: the save-time check reads the configuration as
written, and a variable can be changed after the configuration was saved.

Widen the roles (`eddi.caller-identity.author-roles=eddi-admin,eddi-editor`) only
when every editor is trusted with the privileges of every user who chats with
their agents.

The same reference works in an **MCP server's `apiKey`**, so a tool call reaches
that server as the chatting user rather than as a standing service principal.
Only the tool call carries the caller — the handshake and `tools/list` do not,
because the client is cached and a session opened with one user's token would be
reused by everyone after them. See
[`mcp-server.md`](mcp-server.md#calling-an-mcp-server-as-the-chatting-user).

### Per-turn credentials from secret context

When EDDI's own OIDC is off, `${caller:token}` has no caller to forward. An
application that hands EDDI its user's own bearer token with every request — as a
context entry marked secret, re-supplied on a HITL resume — references it with
`${context:<key>}`:

```json
"headers": {
  "Authorization": "Bearer ${context:userToken}"
}
```

The client sends the value with each say (and resume) request:

```json
"context": { "userToken": { "type": "string", "value": "eyJ…", "secret": true } }
```

This is the **recommended form**. `Bearer {context.userToken}` (a plain Qute
template) works too, but it is only templating: it renders into any part of the
request, towards any host, and renders `Bearer ` when the value is missing. The
reference follows the `${caller:token}` rules instead:

- **Secret entries only.** An entry without `"secret": true` is refused: only
  secret entries are scrubbed from the stored conversation when the turn ends.
- **Headers only.** A reference in the path, a query parameter or the body is
  refused, never resolved.
- **Written in the header itself**, as a lone reference optionally after a scheme
  (`Bearer ${context:userToken}`). A value mixing it with other text is refused,
  and so is a reference that user input, an API response or a `${vars:…}` value
  rendered into the header.
- **Only to the configuration's own host.** The request must go to the origin of
  the httpcalls configuration's `targetServerUrl`; an absolute path naming another
  host is refused, and so is a `targetServerUrl` that is itself a template.
  Redirects are not followed for such a request.
- **Over https.** Plain http is refused unless the host is this machine
  (localhost, 127.0.0.0/8, ::1, judged as an address, not as text).
- **Fails closed.** A missing or empty entry — or, on a resumed turn, a value the
  client did not send again — fails the call instead of sending `Bearer `.
- **Never stored.** The resolved value joins the call's redaction set: it is
  removed by value from the request record in conversation memory, the approval
  preview, error bodies and log lines, whatever the header is called.

`setup-api` accepts the reference as `apiAuth` (`"apiAuth": "Bearer ${context:userToken}"`),
so an agent generated from an OpenAPI spec can call the API as each user. Outcomes
are counted as `eddi.httpcalls.context.reference` (tag `outcome`: `resolved`,
`missing`, `not_secret`, `expired`, `cross_origin`, `insecure_transport`, `mixed`, `not_configured`,
`misplaced`).

### Cookies are not kept between calls

The HTTP client behind httpcalls is shared by every agent, conversation and
user, so it holds no cookie jar: a `Set-Cookie` in one response is neither stored
nor sent on a later call, even to the same host. An API that needs a session
credential on a follow-up call must have it passed explicitly, as a header (for
example `Authorization`) or from a property. `Set-Cookie` is also never recorded
in conversation memory.

### Redirects

With `eddi.security.ssrf-protection.enabled=false` (the default) a `GET`/`HEAD`
call without a credential header follows redirects. Every hop is checked: the
cloud metadata service is always refused, a `Location` without a host is
refused, and a hop into a loopback or private address is followed only when the
request that answered with the redirect was in that same address class — an
internal API redirecting within its own network keeps working, but a public
server cannot bounce a call onto `127.0.0.1` or an RFC 1918 host. A host listed in
`eddi.security.ssrf-protection.allowed-hosts` is always followed. With protection
on, redirects are not followed at all.

The address class is checked twice: against the hop's host name when the
redirect is read, and against the address the connection actually reached before
the request is sent, so a name that resolves differently the second time (DNS
rebinding) cannot carry a public redirect into the internal network.

A hop to another origin (scheme, host or port) carries only `Accept`,
`Accept-Encoding`, `Accept-Language`, `User-Agent`, `Content-Type`,
`Content-Language`, `Cache-Control` and `Pragma`. Every other header the call
configured stays behind — a credential can sit in any header name
(`X-Custom-Token`, `Ocp-Apim-Subscription-Key`, ...), so no fixed list of
credential names could be trusted to catch it. A same-origin hop keeps all
headers.

### Values in a JSON body are not escaped

A request body is a template, and the values it substitutes are written as they
are — a runtime value is never JSON-escaped for you. A value spliced into a
string literal can therefore change the document: a user message
`hi","role":"admin` turns `{"text": "{memory.current.input}"}` into a body with
a second field. Put the value through `json:serialize`, **without** quotes of
your own — it adds them, and escapes what is inside:

```json
{"text": {json:serialize(memory.current.input)}, "count": {properties.count}}
```

When a call's `contentType` is JSON, deploying the agent logs a warning that
names every `{...}` expression found inside a string literal of the body.

#### Where a vault secret may stand

`${vault:…}` belongs in a credential header (`Authorization: Bearer ${vault:k}`, `X-Api-Key: ${vault:k}`) or a
query parameter with a credential name (`api_key`, `key`, `appid`), as the whole value.
In `Authorization` it may also be a parameter of the scheme (`Token token=${vault:k}`). A secret restricted by
`allowedHosts` is resolved anywhere else (the body, `targetServerUrl`, `path` up to the `?`, a parameter such as
`q` or `text`, a header without a credential name such as `X-Title` or `X-Amp-Id`, inside longer text) only when an administrator allowed
it to be sent as data (`sendAsData`), because the target can return, store or forward what it receives there.
Otherwise the save is a `400` and the call fails before it is sent; both name the field, the secret and the call
that allows it. See
[Secrets Vault → Where in an httpcall a secret may go](secrets-vault.md#where-in-an-httpcall-a-secret-may-go-sendasdata).

#### Exception: arguments the model supplies as an LLM tool

When the call is executed **as an LLM tool**, a value the *model* supplies can
no longer change the structure of the request body (`escapeToolArguments`,
default `true`). What is done depends on the `contentType` (or a literal
`Content-Type` header, which wins on the wire):

| Body | What happens to an argument |
| --- | --- |
| JSON: `application/json`, `text/json`, any `+json` | JSON-escaped and checked, as described below |
| Form: `application/x-www-form-urlencoded` | Percent-encoded. `Tom & Jerry` or `50% off` reaches the receiver as exactly that text. Do not ask the model to encode values itself; they would be encoded twice |
| XML: `application/xml`, `text/xml`, any `+xml` | Written with XML entities, so text and quoted attribute values arrive unchanged. A control character XML cannot carry is refused |
| `multipart/*` | Sent as it is. Refused when it contains the part delimiter or completes one with the text beside it, or a line break or quote in a value that a part's header lines print (any line break, or dashes that start a line, when the content type names no `boundary` or a templated one). With `filename="{file.name}"` only `name` is held to the header rule; `{file.content}` below it may have both. A header read that is not a plain path (`{file.get('name')}`) holds the whole argument to it; deploying the agent logs a warning. Where the parts of an `{#if}`, `{#when}` or loop end differently, the stricter place counts. References are handled after this check: a `${vars:…}` in the text is still replaced by the variable's value, and a call is refused when a value brings in a credential reference the template does not have |
| Anything else (`text/plain`, `application/x-ndjson`, …) | Sent as it is; deploying the agent logs a warning naming the argument |

A body that is a single `{variable}` is the model's own document and is not
touched. In an XML body, an argument used as an element or attribute name, in
an unquoted position, inside CDATA or inside a comment is not covered: put it
in an element's text or a quoted attribute. CDATA does not decode entities, so
`Tom & Jerry` would arrive there as `Tom &amp; Jerry`; deploying the agent logs a
warning. In a form or XML body a template
that compares, cuts or base64-encodes an argument (`{#if q == 'a b'}`) sees the
encoded text; `{json:serialize(q)}`, also of a field, a loop variable or a
`{#let}`, is the JSON of the original value, encoded as a whole. Set `escapeToolArguments: false` on a call that needs the
raw text.
Deploying the agent logs a warning naming each such expression, and each argument
that stands where a form body expects a field name (`a=b&{extra}`), because it no
longer adds fields of its own.

For a JSON body in detail:

- **Inside a string literal** the value is JSON-escaped, however the template
  reads it: `"{name}"`, `"{user.name}"`, `"{data:name}"`, an alias such as
  `{#let v=name}{v}`, `{#each tags}"{it}"…{/each}` or `{#for t in tags}`, a
  `forEach` item of an array argument, a map key, or the text of a whole map or
  list (`"{meta}"` prints the map as its own JSON, escaped). `x","role":"admin`
  stays the content of that one string. When the string itself holds a JSON
  document the template wrote (`"payload": "{\"q\":\"{name}\"}"`), that inner
  document is compared too: a value with a quote, backslash or line break, which
  would break or extend it, is refused. Send such text in a field of its own.
- **A plain `{name}` outside a string** (`"count": {count}`,
  `"filter": {filter}`) is written as the argument's JSON. With an
  `argumentSchema` it is the value exactly as the schema check validated it —
  a declared string is always a quoted string, numbers keep their digits
  (`12345678901234567890.12` is sent as written). Without a schema, text that
  is valid JSON is sent as that JSON (`"5"` becomes `5`, `"[1,2]"` an array), any
  other text as a quoted string (`abc` becomes `"abc"`, `1,2` becomes `"1,2"`).
  A number too large for a double (`1e999`) is refused — in a plain slot and in
  any other use outside a string (`{n ?: 0}`) alike; inside a string it is text.
  The check is per value: a template that joins two finite fragments into one
  number (`{a ?: 0}{b ?: 0}`, two 155-digit integers) is not caught, and sends
  that out-of-range number. Do not build a number from more than one argument.
  A plain `{name}` whose position the guard cannot classify — sections before it
  leave it inside a string in one branch and outside in another, as in
  `{#if q}"{/if}{name}{#if q}"{/if}` — is refused when the schema declares
  `name` a string, because it could go out as a number; put the quoted and the
  bare read in separate branches.
- **Anything else outside a string that reads an argument** — `{id ?: 0}`,
  `{n.or(10)}`, an alias like `[{#each ids}{it}…{/each}]` — is checked on every
  call: the body is rendered a second time with inert stand-ins and must parse
  as JSON of the same structure. A value that is a single JSON token (a number,
  `true`, `false` or `null`) passes; a plain word such as `ready` is not JSON
  there, so `{status ?: 'ready'}` sending it is refused, and so is `1,2,3` — with
  a tool error, and the request is not sent. Text belongs in a quoted position
  (`"{status ?: 'ready'}"`) or in a plain `{status}` slot, which quotes it. Deploying the agent logs a warning naming each such
  construct, so the operator sees it before a user does. A value with no
  character that can form JSON structure (no quote, backslash, brace, bracket,
  comma, colon, `$` or control character — `express delivery` qualifies) is
  kept as it is in the second render, so a condition such as
  `{#if mode == 'express delivery'}` takes the same branch in both. The
  converse is a known limit: a value — or a key of a map argument — that does
  hold such a character is replaced in the second render, so a condition that
  compares it with a literal holding one (`{#if mode == 'a:b'}`), or a lookup by
  such a literal key (`{meta['sku:retail'] ?: 'unknown'}`), can take a different
  path in the two renders, and the call is then refused (`reason=structure`)
  although it was safe. It fails closed; set `escapeToolArguments: false` on a
  call that needs such a lookup, which turns off the argument guards for it.
- **Text the template computes** is not the same in the two renders, and is
  judged by where it stands instead of by its text. A lone
  `{json:serialize(...)}` outside a string prints exactly one JSON value,
  whatever it reads, so that position accepts any one value:
  `"raw": {json:serialize(encoder:base64Url(str:concat('To: ', to, ...)))}` is
  sent for a `to` or a message text with commas, colons, quotes and line
  breaks. A call into a helper namespace (`encoder:`, `uuidUtils:`, `str:`,
  `time:`) inside a string literal — `"key": "{uuidUtils:generateUUID()}"`,
  `"token": "{encoder:base64(name)}"` — may print any text, as long as it stays
  inside that one string. What is still refused: a helper call *outside* a
  string, unless it prints the same single JSON token in both renders; a
  `{json:serialize(...)}` inside quotes (its own quotes end the string); and a
  condition on computed text (`{#if name.contains(',')}`) that picks a
  different branch for the stand-in. Put computed text in a quoted position or
  inside `json:serialize`.
- **Argument names.** A template can read an argument whose name is one
  identifier: letters, digits, `_`, `-` and `$`. On a call without an
  `argumentSchema` the model chooses the keys it sends; a key with a dot, a
  space, a bracket or a colon (`properties.userId`) is not an argument any
  expression reads, and it never changes how the author's own
  `{properties.userId}` is read. A key that starts with `eddiJsonVal_` or
  `eddiJsonRaw_` is dropped like a key that collides with `properties` or
  `context`.
- **Every body rendered this way must be valid JSON** once the arguments are in;
  one that is not — or that renders **empty**, for example because an argument
  switched off the section holding the whole document — is refused rather than
  sent. The refusal never quotes the value.
- **No `${...}` reference from an argument**: `${vars:…}`, `${vault:…}` and the
  other references are resolved *after* the body is rendered, and a variable's
  value is not escaped when it expands. So every `{` an argument puts into the
  body is sent as the JSON escape `\u007b`: the API receives the same text, but
  `${vars:greeting}` from an argument stays that literal text and is never
  expanded. An argument read by `{json:…}`, which prints it unescaped, is
  refused when it could form a reference there: a `${name:` inside it for
  `json:serialize`, and for `json:deserialize`, which prints the decoded text,
  also decoded text that starts with the `{name:` part. References the template or author data write are resolved as usual.
- **`json:` reads the argument by its own name**: a `{json:…}` expression that
  reads an argument through a section variable — `{#let v=name}{json:serialize(v)}`,
  `{#for t in tags}{json:serialize(t)}`, `{json:serialize(it)}` in an `{#each}`
  over an argument, a name inside a `{#with}` over an argument (or any argument
  name inside a `{#with}`), `{json:serialize(this.name)}` — would serialise the
  escaped copy that variable holds, and the API would decode extra backslashes.
  Every call of such a template is refused (`reason=raw_alias`) and deploying the
  agent logs a warning naming the expression. Read the argument itself inside
  `json:` (`{json:serialize(name)}`, or `{json:serialize(data:name)}` inside a
  `{#with}`). Each `{#let}` variable is judged on its own value
  (`{#let v=name label=properties.label}` only taints `v`), and a `data:` read
  of a named root that is not an argument (`data:properties.label`) is author
  data; `data:this`, `data:values`, `data:entrySet`, `data:get(…)` and the other
  views of the whole data map count as reading arguments.
- **Headers**: a rendered header value that contains a control character (such
  as a line break) is refused, whichever way the template read the value. It is
  judged after `${vars:…}` expansion, so a variable an argument names cannot
  carry one past the check. This check applies to every tool call with a
  templated header, whatever its `contentType`, and `escapeToolArguments: false`
  turns it off together with the body escaping.
- **`forEach` over an argument array**: the item is model text too (the path's
  first key is read the way the selector reads it, so `order-items` is one
  key). An item that is refused refuses the whole call before any item is sent.
- **Retries**: each attempt is rendered from the live template data. A typed
  argument's validated value (and with it the JSON type the schema declared) is
  used only while the live binding still equals it — a response saved under the
  argument's name with different text, or a value a `scope: "secret"`
  instruction vaulted and scrubbed, is what the retry renders. A retry refused
  here is not sent; the tool result is the attempt that was, with a
  `retryNotSent` entry saying so.

The check costs one extra render of the body and two JSON parses for every
guarded body render — each `forEach` item and each retry renders the body again
and pays it again. It runs for a JSON body that names an argument, or that reads
the template data map itself through `this` or `data:` (which reach every
argument without naming one). In a `forEach`, the guarded copies of the array
and the other arguments are made once per call, not once per item; the rendered
body and the parsed trees are not cached. Refusals are counted in
`eddi.httpcalls.tool.argument.refused` (tag `reason`: `bare_value`, `not_json`,
`empty`, `structure`, `reference`, `header`, `raw_alias`, `path`), once per refused call
(or refused retry), however often the tool loop rendered its request before
refusing it. A call refused before
its first attempt was sent counts as not executed for the tool loop (an audit
sample of executed calls never records it). A refused retry only stops that
retry: the attempt sent before it was executed and counts as such, and its
result carries `retryNotSent`.

Whether the body is JSON is read from `contentType` and from a `Content-Type`
among the call's `headers`: the header is what goes out on the wire, so a call
that leaves `contentType` empty and sets the header is guarded as well.

Not changed: the body of a call whose template is a single variable
(`{requestBody}`, the model writes the whole document and the body guard
validates it), the value `{json:serialize(...)}` expressions read (still the
raw argument — they are the author's own escaping; an argument they read that
could form a reference is refused before serialisation, see **No `${...}`
reference from an argument** above), a body that does not mention any
argument, URL path and query values (percent-encoded per segment; see
[Values in the request path](#values-in-the-request-path)), a call
triggered by a behavior rule (a call with `actions` runs there unescaped, so the
deploy-time warning keeps naming its argument expressions), a call an LLM task
runs as `httpCallRag` (the user's input is bound as `userInput` and substituted
as it is, so write `{json:serialize(userInput)}`; the deploy-time warning names
`"{userInput}"` even when the call declares it as a parameter), and everything
the author controls
(`{properties.x}`, `{context.y}`, `{memory...}`, API responses) — those keep
the rules above, including the deploy-time warning. A `preRequest` property
instruction that copies an argument into a property makes it author data from
then on: `{properties.x}` is not escaped. Set `"escapeToolArguments": false` on a
call that builds JSON out of argument text on purpose; the author then owns
escaping, and the warning applies to that call again.

String methods on an argument (`{name.length}`, `{name.substring(0,10)}`)
operate on the escaped text inside a string literal; a cut that leaves a
dangling `\` makes the body invalid JSON and the call is refused. Prefer
`argumentSchema` constraints (`maxLength`) over cutting in the template.

### Values in the request path

A value substituted into `request.path` is percent-encoded, `/`, `?` and `#`
included, so it is sent as one path segment. This holds for tool arguments,
properties, context and every other text in a map or a list, map keys included. To go through a map, read `{it.key}` and `{it.value}`. Text that an expression reads
from another object, by a getter for instance, is not encoded; the check below covers it too. A server that decodes `%2F`
before it routes sees a `/` there.

One kind of value is refused: a segment that contains a value may not read `.` or
`..` once decoded, because a server resolves such a segment as a step in the
path. That covers a single value (`{id}`), several values side by side (`{a}{b}`)
and literal text with a value (`.{a}`). The decoded value is split at `/` and `\`,
and a `;…` parameter, blanks at the end of a piece and what follows a NUL character, a `?` or a `#` are ignored, so `a/../b` and
`..;v=1` are refused too, while `a/b` is sent. Values such as `6.2.0`, `..name` or
`a..b` are sent as they are, and so is a `.` or `..` segment the author wrote in
the path, `{#if}` sections included, or an operator wrote in a `${vars:…}` value.
Dots written inside an expression, such as the default in `{id ?: '..'}`, count as
the value's and are refused; write them in an `{#if}` section instead. The check
does not know what a `${vars:…}` value will be, so it treats one as the end of a
segment: `${vars:prefix}{id}` is refused for the id `..`.

- **LLM tool call:** nothing is sent. The model gets a message that names the
  path's placeholders and asks for a name or id, and the turn goes on. A gated
  call is normally refused before anyone is asked to approve it. Counted under
  `reason=path`. With `forEach`, one such item refuses the whole call.
- **Call triggered by a behavior rule:** the step fails like any request that
  cannot be built. The reason is in the server log; the task error, which chat
  users can read, only says that the call was not sent. With
  `forEach`, only that item is not sent. A `batchRequests` batch is refused as a
  whole.

### Running behind a reverse proxy

The origin is taken from the inbound request as EDDI sees it. Behind a
TLS-terminating proxy or ingress, that is the *internal* hop — something like
`http://10.0.0.5:8080` — while the caller addressed `https://eddi.example`. The
two do not match, so `${caller:token}` fails closed and the agent reports that
the call targets a different origin, with nothing obviously wrong in the config.

If EDDI runs behind a proxy, enable forwarded-header handling so the request
reflects what the caller actually addressed:

```properties
quarkus.http.proxy.proxy-address-forwarding=true
quarkus.http.proxy.enable-forwarded-host=true
# The proxy's address(es) — only forwarded headers arriving FROM these are honoured
quarkus.http.proxy.trusted-proxies=10.0.0.5,10.0.1.0/24
```

This is deliberately **not** on by default. It makes EDDI trust `X-Forwarded-*`
headers, which any client can send — safe when a trusted proxy overwrites them,
wrong when EDDI is directly reachable. Turn it on only together with a proxy
that sets those headers itself, and **always set `trusted-proxies`** alongside:
without it Quarkus honours forwarded headers from *every* source address, so a
client that can reach EDDI directly (another pod, a host on the LAN, a port-forward)
spoofs its own origin, which is exactly the check `${caller:token}` relies on. The
value is a comma-separated list of the proxy's IPs or CIDRs (hostnames resolve
once at startup; use addresses). With `trusted-proxies` set, a request whose
peer address is not in the list has its forwarded headers ignored.

## HttpCalls Configuration

In this article we will talk about EDDI's **`httpCalls`** **feature** (calling other `JSON` APIs).

The **`httpCalls`** feature allows a **Agent** to consume **3rd** party APIs and use the `JSON` response in another **`httpCall`** (for **authentication** or requesting a token for instance) or directly print the results in Agent's `Output,` this means, for example, you can call a weather API and use the `JSON` response in your Agent's output if the user asks about today's weather or the week's forecast!

We will emphasize the `httpCall` model and go through an example step by step, you can also download the example in **Postman** collection format and run the steps.

## Model and API endpoint

```javascript
{
  "targetServerUrl": "string",
  "description": "string",
  "httpCalls": [
    {
      "name": "string",
      "description": "string",
      "parameters": { "<name>": "<description>" },
      "saveResponse": boolean,
      "fireAndForget": boolean,
      "responseObjectName": "string",
      "responseHeaderObjectName": "string",
      "timeoutInMillis": integer,
      "maxResponseSizeInBytes": integer,
      "actions": [
        "string"
      ],
      "forEach": {
        "pathToTargetArray": "string",
        "iterationObjectName": "string",
        "templateFilterExpression": "string",
        "maxItems": integer,
        "maxConcurrency": integer,
        "onItemFailure": "continue | fail",
        "maxTotalResponseSizeInBytes": integer
      },
      "preRequest": {
        "delayBeforeExecutingInMillis": integer,
        "propertyInstructions": [ <property instruction, as in postResponse> ],
        "batchRequests": {
          "pathToTargetArray": "string",
          "iterationObjectName": "string",
          "templateFilterExpression": "string",
          "executeCallsSequentially": boolean,
          "maxBatchSize": integer
        }
      },
      "request": {
        "path": "string",
        "headers": {},
        "queryParams": {},
        "method": "string",
        "contentType": "string",
        "body": "string"
      },
      "postResponse": {
        "retryApiCallInstruction": {
          "maxRetries": integer,
          "exponentialBackoffDelayInMillis": integer,
          "maxBackoffDelayInMillis": integer,
          "retryOnHttpCodes": [ <array of Integers> ],
          "responseValuePathMatchers": [
            { "valuePath": "string", "equals": "string", "contains": "string", "trueIfNoMatch": boolean }
          ]
        },
        "outputBuildInstructions": [
          {
            "pathToTargetArray": "String",
            "iterationObjectName": "String",
            "templateFilterExpression": "String",
            "outputType": "String",
            "outputValue": "String",
            "httpCodeValidator": { "runOnHttpCode": [ <array of Integers> ], "skipOnHttpCode": [ <array of Integers> ] }
          }
        ],
        "qrBuildInstructions": [
          {
            "pathToTargetArray": "String",
            "iterationObjectName": "String",
            "templateFilterExpression": "String",
            "quickReplyValue": "String",
            "quickReplyExpressions": "String",
            "httpCodeValidator": { "runOnHttpCode": [ <array of Integers> ], "skipOnHttpCode": [ <array of Integers> ] }
          }
        ],
        "propertyInstructions": [
          {
            "name": "string",
            "valueString": "string",
            "scope": "string",
            "visibility": "string",
            "fromObjectPath": "<responseObjectName>.something.something",
            "toObjectPath": "string",
            "convertToObject": boolean,
            "override": boolean,
            "runOnValidationError": boolean,
            "httpCodeValidator": {
              "runOnHttpCode": [
                <array of Integers>
              ],
              "skipOnHttpCode": [
                <array of Integers>
              ]
            }
          }
        ]
      }
    }
  ]
}
```

### Description

An `httpCall` configuration is mainly composed of the `targetServerUrl` and the `array` of `httpCalls`, the latter will have request where you put all details about your actual **http request** (`method`,`path`,`headers`, etc..) and postResponse where you can define what happens after the `httpCall` has been executed and a `response` has been received; such as quick replies by using `qrBuildInstruction`.

You can use _**`{memory.current.httpCalls.<responseObjectName>}`**_ to access your `JSON` object, so you can use it in `output templating` or in another `httpCall`, for example an `httpCall` will get the `oAuth` `token` and another `httpCall` will use in the `http` `headers` to authenticate to an API.

### Description of the model

| Element                                                                     | Description                                                                                                                                                                                                                      |
| --------------------------------------------------------------------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| targetServerUrl                                                             | (`String`) `root/context` path of the `httpCall` (e.g `http://example.com/api)`                                                                                                                                                  |
| description                                                                 | (`String`, optional) one-line summary of this group of calls. Shown by `discover_tools` when an LLM task loads its http tools lazily (`lazySources: ["http"]`, see [Lazy tool loading](langchain.md#lazy-tool-loading)); the OpenAPI generator fills it from the tag|
| httpCall.saveResponse                                                       | (`Boolean`) whether to save the `JSON` response into `{memory.current.httpCalls}`. `true` requires a `responseObjectName`; saving a config that sets one without the other is refused with `400`, because the executor would have nothing to store the body under                                      |
| httpCall.fireAndForget                                                      | (`Boolean`) whether to execute the request without waiting for a response to be returned, (useful for `POST`)                                                                                                                    |
| httpCall.responseObjectName                                                 | (`String`) name of the `JSON` object so it can be accessed from other `httpCalls` or `outputsets`.                                                                                                                               |
| httpCall.responseHeaderObjectName                                           | (`String`) name under which the RESPONSE headers are stored, reachable as `{memory.current.httpCalls.<responseHeaderObjectName>.<Header-Name>}` and, for an LLM tool, returned under the result's `headers` key. Unset by default — set it only when the answer you need is in a header (a `201`'s `Location`, say) rather than the body, since headers reach conversation memory unredacted. Header names are matched case-insensitively, and credential-bearing headers (`Set-Cookie`, `WWW-Authenticate`, …) are never stored. |
| httpCall.description                                                        | (`String`) what the call does, in natural language — shown to an LLM when the call is offered as a tool.                                                                                                                       |
| httpCall.parameters                                                         | (`Map<String, String>`) parameter name → description, for an LLM calling the call as a tool.                                                                                                                                    |
| httpCall.argumentSchema                                                     | (`Object`, unset by default) JSON Schema of the tool arguments: one object whose `properties` are the tool parameters. When set, the tool's parameters are **typed** from it and a call that violates it is refused **before the approval gate** — see [Argument schema](#argument-schema-for-llm-tools). Unset keeps string parameters and no validation; tool arguments are still escaped in a JSON body unless `escapeToolArguments` is `false`. Generated by the OpenAPI tool builder. |
| httpCall.escapeToolArguments                                                | (`Boolean`, default `true`) values the model supplies as tool arguments cannot change the structure of a JSON, form or XML body, and a header carrying a control character is refused (see [Exception: arguments the model supplies as an LLM tool](#exception-arguments-the-model-supplies-as-an-llm-tool)); `false` restores raw substitution. |
| httpCall.unknownFields                                                      | (`String`, default `reject` when a schema is set) what happens to an argument field the schema does not declare: `reject` refuses the call, `drop` removes the field before the request is built, `allow` passes it through. An explicit `additionalProperties: true` keeps the field under every mode; an explicit `false` is refused under `reject` and `allow`, and under `drop` the field is removed (so it is never sent). Any other value is refused at save time. |
| httpCall.actions                                                            | (`List<String>`) the behavior-rule actions that trigger this call (`"*"` matches any action).                                                                                                                                   |
| httpCall.timeoutInMillis                                                    | (`Integer`) request timeout for this call; unset falls back to `eddi.httpcalls.default-timeout-millis` (30 s).                                                                                                                  |
| httpCall.maxResponseSizeInBytes                                             | (`Integer`) how much of the response body is kept in conversation memory. A larger body is **truncated** (with a warning) rather than failing the call; unset falls back to `eddi.httpcalls.default-max-response-size-bytes` (2 MB). |
| httpCall.forEach                                                            | (`Object`, unset by default) run the call once per element of an array and store every element's result as one array — see [forEach](#foreach--one-call-per-element). Unset sends exactly one request, as before.            |
| httpCall.forEach.pathToTargetArray                                          | (`String`, required) plain dot path to the array in the template data, e.g. `properties.orders` — the notation of `fromObjectPath`, not a template. Nothing there is an empty loop; something other than an array fails the call. |
| httpCall.forEach.iterationObjectName                                        | (`String`, default `item`) the name the current element is bound to — the element itself, so `{item.id}` works.                                                                                                                 |
| httpCall.forEach.templateFilterExpression                                   | (`String`) optional Qute condition per element, e.g. `item.active`; elements for which it is false are skipped.                                                                                                                  |
| httpCall.forEach.maxItems                                                   | (`Integer`, default and ceiling as `batchRequests.maxBatchSize`: `100` / `1000`, see `eddi.httpcalls.batch.*`) more elements refuses the call before anything is sent. Saving a value above the ceiling is refused with `400`. |
| httpCall.forEach.maxConcurrency                                             | (`Integer`, default `1`, at most `16`) items in flight at once, on virtual threads. Saving a value outside `1..16` is refused.                                                                                                    |
| httpCall.forEach.onItemFailure                                              | (`String`, default `continue`) `continue` records each failed item and goes on; `fail` fails the step once every item has finished — after the results are stored. Any other value is refused at save time.                     |
| httpCall.forEach.maxTotalResponseSizeInBytes                                | (`Integer`, default: the call's `maxResponseSizeInBytes`) budget for every item's stored body together; bodies past it are dropped (status kept) and marked `bodyDropped`.                                                         |
| httpCall.preRequest.delayBeforeExecutingInMillis                            | (`Integer`, default `0`) wait this long before sending the request.                                                                                                                                                            |
| httpCall.preRequest.propertyInstructions                                    | (`List`) property instructions run before the request is built, with the same fields and behaviour as `postResponse.propertyInstructions` (no HTTP-code gate).                                                                  |
| httpCall.preRequest.batchRequests.executeCallsSequentially                  | (`Boolean`, default `false`) send the expanded batch requests one after another instead of concurrently. In either mode a request that fails (a timeout, a refused connection) is logged with its position in the batch and the rest are still sent. |
| httpCall.preRequest.batchRequests.pathToTargetArray                         | (`String`) `JSON` path to the target array to be used as body of requests e.g: "`memory.current.output`". Only honoured when `fireAndForget` is `true`; on a call that waits for a response the batch instruction is ignored and exactly one request is sent — use [`forEach`](#foreach--one-call-per-element) to collect per-element results. |
| httpCall.preRequest.batchRequests.iterationObjectName                       | (`String`) name of the variable to be used for each element of array found in `pathToTargetArray`                                                                                                                                |
| httpCall.preRequest.batchRequests.maxBatchSize                              | (`Integer`, default `100`, at most `1000` — both operator-configurable, see `eddi.httpcalls.batch.*` in the [configuration reference](configuration-reference.md)) most requests the batch may expand into. A target array with more elements refuses the whole call — nothing is sent and the turn fails with a message naming the limit — instead of silently dropping the tail. Saving a value above the ceiling is refused with `400`. |
| httpCall.request.path                                                       | (`String`) path below the `targetServerUrl` of the `httpCall` (e.g /`books`)                                                                                                                                                         |
| httpCall.request.headers                                                    | (`Array`:\<key, value> ) for each `httpCall HTTP header`                                                                                                                                                                         |
| httpCall.request.queryParams                                                | (`Array`: \<key, value>) for each `httpCall` query parameter                                                                                                                                                                     |
| httpCall.request.optionalQueryParams                                        | (`List<String>`, default none) keys of `queryParams` that are left off the request when their value renders empty, instead of being sent as `?name=`. Set by tools generated from an OpenAPI spec for query parameters it does not mark required; without it every query parameter is sent. |
| httpCall.request.method                                                     | (`String`) `HTTP` Method of the `httpCall` (e.g `GET`,`POST`,etc...)                                                                                                                                                             |
| httpCall.request.contentType                                                | (`String`) value of the `contentType HTTP header` of the `httpCall`                                                                                                                                                              |
| httpCall.request.body                                                       | (`String`) an escaped `JSON` object that goes in the `HTTP Request` body if needed.                                                                                                                                              |
| httpCall.postResponse.retryApiCallInstruction.maxRetries                    | (`Integer`, default `3`) how often the call is repeated when a retry condition below matches. Only the final attempt's outcome is kept: a failed attempt's `{responseObjectName}Error` and `{responseObjectName}HttpCode` are visible to the retry conditions of that attempt only, and a retry that succeeds leaves neither behind. |
| httpCall.postResponse.retryApiCallInstruction.exponentialBackoffDelayInMillis | (`Integer`, default `1000`) base delay of the exponential backoff between attempts.                                                                                                                                            |
| httpCall.postResponse.retryApiCallInstruction.maxBackoffDelayInMillis       | (`Integer`) upper bound for one backoff delay — the engine clamps it to 30 s in any case.                                                                                                                                      |
| httpCall.postResponse.retryApiCallInstruction.retryOnHttpCodes              | (`List<Integer>`, default `[502, 503]`) response codes that trigger a retry.                                                                                                                                                   |
| httpCall.postResponse.retryApiCallInstruction.responseValuePathMatchers     | (`List`) `{valuePath, equals, contains, trueIfNoMatch}` checks on the response; a match (or, with `trueIfNoMatch`, a non-match) triggers a retry.                                                                                |
| httpCall.postResponse.outputBuildInstructions[]                             | (`List`) builds output items from the response: one item of `outputType` per element of `pathToTargetArray` (bound to `iterationObjectName`, optionally filtered by `templateFilterExpression`), its text rendered from `outputValue`. Without `pathToTargetArray`, `outputValue` is rendered once. The items reach the reply through the output task. Each instruction also takes an `httpCodeValidator`, with the defaults described below. |
| httpCall.postResponse.qrBuildInstructions[].pathToTargetArray               | (`String`) path to the array in your `JSON` **response data.**                                                                                                                                                                   |
| httpCall.postResponse.qrBuildInstructions[].iterationObjectName             | (`String`) a variable name that will point to the `TargetArray.`                                                                                                                                                                 |
| httpCall.postResponse.qrBuildInstructions[].quickReplyValue                 | (`String`) `Qute expression` to use as a `quickReply` value.                                                                                                                                                                |
| httpCall.postResponse.qrBuildInstructions[].quickReplyExpressions           | (`String`) `expression` to retrieve a property from `iterationObjectName`. `templateFilterExpression` and `httpCodeValidator` work as for `outputBuildInstructions`. A value substituted here is data: `(`, `)` and `,` are removed from it and a value of `*` is dropped (logged once per template at WARN), so the response can supply a name, not a whole expression — write `confirm({reply.id})`, not `{reply.action}` holding `confirm(order)`. |
| httpCall.postResponse.propertyInstructions.name                             | (`String`) name of property to be used in templating                                                                                                                                                                             |
| httpCall.postResponse.propertyInstructions.valueString                      | (`String`) a static value (a template) used when `fromObjectPath` is not defined. Typed siblings exist for other value types: `valueInt`, `valueLong`, `valueFloat`, `valueDouble`, `valueBoolean`, `valueObject`, `valueList`. |
| httpCall.postResponse.propertyInstructions.scope                            | <p>(<code>String</code>) one of: </p><p><code>step</code> for this user interaction only, </p><p><code>conversation</code> for the entire conversation, </p><p><code>longTerm</code> across conversations, </p><p><code>secret</code> vaulted — see [Properties](properties.md#secret-properties)</p> |
| httpCall.postResponse.propertyInstructions.visibility                       | (`String`) `self`, `group` or `global` — who can read a `longTerm` property; see [Properties](properties.md#visibility-v6).                                                                                                      |
| httpCall.postResponse.propertyInstructions.fromObjectPath                   | (`String`) path to the value, starting at the call's `responseObjectName` — e.g. `weatherApi.main.temp` (there is no `httpCalls.` root here). The value is response data and is never rendered as a template (only `valueString` is). It is stored **as found, with its type**: a string as a string (or, with `convertToObject` and a value shaped like a JSON object, parsed into an object), a number as `valueInt` / `valueLong` / `valueDouble`, a boolean as a boolean, an object or array as `valueObject` / `valueList`. A path that resolves to nothing sets nothing. |
| httpCall.postResponse.propertyInstructions.toObjectPath                     | (`String`) instead of setting a property, copy the value found at `fromObjectPath` to this path in the template data of the current task.                                                                                       |
| httpCall.postResponse.propertyInstructions.convertToObject                  | (`Boolean`, default `false`) parse a string value shaped like a JSON object (`{...}`) into an object.                                                                                                                          |
| httpCall.postResponse.propertyInstructions.override                         | (`Boolean`, default `true`) `false` leaves an already-set property alone.                                                                                                                                                        |
| httpCall.postResponse.propertyInstructions.runOnValidationError             | (`Boolean`, default `false`) also run the instruction when the call ended in a validation error (an MCP call's error path uses this).                                                                                         |
| httpCall.postResponse.propertyInstructions.httpCodeValidator.runOnHttpCode  | (`Array`: \<Integer> ) a list of http code that enables this property instruction e.g \[`200`]. Unset: `[200, 201]`                                                                                                             |
| httpCall.postResponse.propertyInstructions.httpCodeValidator.skipOnHttpCode | (`Array`: \<Integer>) list of http codes that skip this property instruction e.g \[`500,501,400`]. Unset: `[0, 400, 401, 402, 403, 404, 409, 410, 500, 501, 502]` (`0` = no response) |

A property instruction here runs on the same implementation as a `property.json` instruction, so the two store the same values. A failing one (a template that does not render) no longer disappears into the log: it is logged with the conversation id and recorded in the step under `propertyInstructions:errors`, and the remaining instructions still run. See [Properties](properties.md#via-prepost-request-instructions).

**A missing array is an empty loop.** Quick-reply and output build instructions iterate `pathToTargetArray` with `.orEmpty` appended (unless you already wrote it, or use `?:`, `??` or `or`), so a response that does not contain the array yields no quick replies or output items instead of failing the turn with `Iteration error ... not found`.

### In the Manager

The API calls editor sets these fields in its form. The less common ones are folded:

- **Options**: save the response, fire and forget, `timeoutInMillis`, `maxResponseSizeInBytes`.
- **Repeat for each item**: `forEach`.
- **Pre-Request**: `batchRequests`, offered once Fire and Forget is on.
- **Checks on a model's arguments**: `argumentSchema`, `unknownFields`, `escapeToolArguments`.
- **Query Parameters**: tick a parameter to list it in `optionalQueryParams`.
- **Post-Response, Retry & Backoff**: `maxBackoffDelayInMillis`.

An empty field uses the default given above, and Save stays off while the server would refuse the call. The batch ceiling is a deployment setting, so a value above it is refused when you save.

### Argument schema (for LLM tools)

An httpcall used as an LLM tool can declare the JSON Schema of its arguments in `argumentSchema`.
Agents generated from an OpenAPI spec get one per operation: the path and query parameters (typed
`integer`, `number`, `boolean` or `string`, with their `enum`; an array or object path/query parameter
stays a string), and the request-body variable with the body's schema, every component `$ref`
resolved. Path parameters and the body variable are required; a query parameter is required only
when the spec marks it `required`, and requiredness inside the body is the spec's own. A query
parameter the model may leave out is also listed in `request.optionalQueryParams`, so an omitted one
is not sent at all and the server applies its own default. `readOnly` body fields are left out.
Tools are named after their `operationId`; when a spec repeats one, the later operation is named by
its method and path (`get_groups_groupid_outcomes`), so no tool is lost to a name collision. Model
providers accept only 1-64 characters of `[A-Za-z0-9_-]` as a tool name and refuse every request of
the agent otherwise, so other characters become `_` (`repos/list-for-org` → `repos_list-for-org`) and a
longer id is cut and ends in eight hex digits of its hash. Each rename is listed in a WARN at import.
Every argument schema of one spec together holds at most 100,000 nodes (10,000 per parameter or
body) and 2,000,000 characters of descriptions, property names and enum values; past that an object
stops adding properties and accepts the rest with any value (an object that forbids a property
stays closed instead, so the rest cannot be sent), and the import logs a WARN. A
`setup-api/sync` that would leave an approval gate naming a tool that no longer exists (a
`requireApproval` or `exempt` entry such as `pets.delete`, now `pets_delete`) is refused with the
reference named, rather than leaving the tool ungated; gates by method and path keep matching.

```json
{
  "name": "inviteMembers",
  "parameters": {"teamId": "The team", "requestBody": "The complete JSON request body, as a single JSON object."},
  "argumentSchema": {
    "type": "object",
    "required": ["teamId", "requestBody"],
    "properties": {
      "teamId": {"type": "integer"},
      "requestBody": {
        "type": "object",
        "required": ["emails", "role"],
        "properties": {
          "emails": {"type": "array", "items": {"type": "string"}, "minItems": 1},
          "role": {"type": "string", "enum": ["manager", "curator"]}
        }
      }
    }
  },
  "unknownFields": "reject",
  "request": {"method": "post", "path": "/teams/{teamId}/invites", "contentType": "application/json", "body": "{requestBody}"}
}
```

What it changes:

- **Typed tool parameters.** The model is offered `teamId` as an integer and `requestBody` as an
  object, so it writes the body as structured arguments instead of one JSON-encoded string. A
  parameter whose schema has no tool-parameter form (no `type`, `anyOf`/`oneOf`, a free-form object
  without `properties`, which Gemini rejects) is offered as a string, as before — and a JSON string
  given for an object or array parameter is still accepted and decoded.
- **Checked before the gate.** A call whose arguments break the schema is not executed and **not
  paused for approval**. The model receives

  ```json
  {"status":"NOT_EXECUTED","reason":"The arguments do not match this tool's schema, ...","violations":["$.requestBody.emails: required","$.requestBody.emials: unknown field (declared fields: emails, role)","$.requestBody.role: must be one of manager, curator"]}
  ```

  and corrects the call on its next iteration. The trace records `tool_error` with
  `error: "argument_schema"` and the violations; the metric is `eddi.tool.arguments.refused`
  (tag `source`). The executor checks again before sending, so an approved call resumed after the
  schema changed is refused too.
- **Rendering.** A string argument is substituted as itself (path and query values are never
  quoted); every other value as its compact JSON — `5`, `true`, `["a"]`, `{"role":"curator"}` —
  never a Java `toString` such as `{role=curator}`. The text is substituted as data into the
  authored placeholder, exactly as a model-written string always was: a `{…}` inside an argument is
  sent as written, never evaluated.

Supported keywords: `type`, `properties`, `required`, `items`, `enum`, boolean
`additionalProperties`, `description`, `nullable`, `minimum`/`maximum` (and the exclusive forms),
`minLength`/`maxLength`, `minItems`/`maxItems`. Anything else — `$ref`, `pattern`, `format`,
compositions — is ignored and accepts any value, so the check never refuses what it cannot read.
Without `argumentSchema` nothing here applies: there is no validation and the parameters stay strings.
One check holds for every httpcall tool, with or without a schema: arguments that are not one JSON
object (single quotes, a comment, an array, `null`) are refused the same way — before the approval
gate and again before sending — with the violation `the arguments are not a valid JSON object`.
Such a call used to run with all its parameters empty, after an approver had been shown the
arguments it dropped. Arguments that are missing or blank still mean a call without parameters.
That does not mean raw rendering — in a JSON body, string substitutions are still escaped, plain bare
values are written as canonical JSON and unsafe bodies are refused
([escapeToolArguments](#exception-arguments-the-model-supplies-as-an-llm-tool)); only
`"escapeToolArguments": false` restores raw substitution.

### Turn deadline

When the agent sets a [turn deadline](langchain.md#turn-deadline) (`turnDeadlineMs`, or the caller's
`X-EDDI-Turn-Deadline-Ms` header), each call's `timeoutInMillis` is clamped to the time the turn has
left after its reserve, and a `retryApiCallInstruction` retry is skipped when its backoff plus a call
of `min(timeoutInMillis, 3 s)` no longer fits — the last response is then used as if the retries had
been exhausted. The first call is always sent while the deadline has not passed; once it has, the call
fails fast instead of being sent. Without a deadline, nothing changes.

Fire-and-forget calls are not bounded by it: they are built on the turn's thread but sent in the background and never awaited, so they add nothing to the turn's duration. LLM tool calls (including these httpcalls when used as tools) are clamped the same way — a tool is not started once the deadline has passed.

A `forEach` call is bounded per item: each item's timeout is clamped as above when it starts, and an item whose turn comes after the deadline is not sent and is recorded as such. The deploy-time worst-case warning counts a `forEach` call once per round — `maxItems` divided by `maxConcurrency`, rounded up.

> **Waiting for a long external operation?** A `retryApiCallInstruction` sleeps on the conversation's
> thread between attempts, and each backoff is capped at 30 seconds — it is meant for transient errors,
> not for polling a render or export that takes minutes. Poll from
> [continuation turns](long-jobs.md#waiting-for-an-external-operation) instead: one short turn per check,
> each traced and bounded by `maxContinuations`.

### forEach — one call per element

`forEach` runs the call once for every element of an array and stores what each element produced as one array, under the call's `responseObjectName`, like any other response. `postResponse` property instructions, output templates and later calls read it as usual — `{properties.x}` once copied, or `{memory.current.httpCalls.<responseObjectName>}`.

```json
{
  "name": "fetchOrderStatus",
  "actions": ["check_orders"],
  "saveResponse": true,
  "responseObjectName": "orderStatus",
  "forEach": {
    "pathToTargetArray": "properties.orderIds",
    "iterationObjectName": "orderId",
    "maxConcurrency": 4
  },
  "request": { "method": "GET", "path": "/orders/{orderId}" }
}
```

Each element of the stored array describes one item, in the order of the source array whatever order the items finished in:

| Field | Meaning |
| --- | --- |
| `index` | the element's position in the source array (filtered elements leave gaps) |
| `ok` | `true` for a `2xx` with no error |
| `httpCode` | the last attempt's status; absent when no response arrived |
| `body` | the body, stored exactly as a single call stores it (parsed JSON, redacted, capped at `maxResponseSizeInBytes`); for a non-`2xx`, the redacted error text. Absent with `saveResponse: false` |
| `headers` | the response headers, when the call sets `responseHeaderObjectName` (credential headers removed) |
| `error` | why the item failed, written by EDDI |
| `timedOut` | `true` when the request timed out |
| `sent` | `false` when nothing was sent (the request could not be built, or the turn deadline had passed) |
| `attempts` | requests sent for this item |
| `bodyDropped` | `true` when the total size budget was spent before this item |

**Which code `postResponse` sees.** When every item succeeded the step runs `postResponse` with `200`; when any failed, with `207` (HTTP's own Multi-Status) and `{responseObjectName}Error` holds a summary such as `2 of 5 forEach items failed`. Property instructions gated on the default codes (`200`, `201`) therefore run only on a complete result; add `207` to `runOnHttpCode` to process a partial one.

**A failing item never cancels its siblings.** Each item records its own error. `onItemFailure: "fail"` turns a partial result into a failed step, but only after every item has finished and the results are stored, so the calls that did succeed — and may have been paid for — stay readable.

**Retries.** `retryApiCallInstruction` applies per item, to responses (`retryOnHttpCodes`, `responseValuePathMatchers` evaluated against the item's own response). **A request that threw — a timeout above all — is never retried**: the API may have processed it (and billed it) even though no answer arrived. The item is marked `timedOut`.

**Bounds.**

- *Items*: more elements than `maxItems` refuses the whole call before anything is sent, instead of silently dropping the tail.
- *Concurrency*: `maxConcurrency` (default `1`, at most `16`) items in flight at once, on virtual threads. The default sends the load the same calls written one after another would; raise it only for an API that tolerates parallel calls.
- *Time*: the [turn deadline](#turn-deadline), per item.
- *Memory*: every body is capped by `maxResponseSizeInBytes`, and all of them together by `maxTotalResponseSizeInBytes` (default: the same value — the array gets what one response would). Conversation memory is loaded on every turn.

**Security is unchanged.** Every item's request is built on the turn's own thread exactly as a single call's is — templating, `${vault:}`, `${connection:}` and `${caller:}` resolution, the SSRF check, the approval scope — and only the sending happens in parallel. The element is bound as template **data**, never as template source: an element containing `{properties.secret}` is sent as that literal text, and one substituted into the path is a single encoded segment. An item whose request cannot be built (a refused reference, say) is not sent and records why; the others still run. A `forEach` call used as an LLM tool cannot be pinned to an approved request fingerprint, since it sends N requests.

**Not combinable** with `fireAndForget` or `preRequest.batchRequests` — saving such a config is refused. `forEach` does not record each item's request in memory (the log has every one, redacted). httpcalls are not cost-tracked; per-item spend checks will plug into the item admission step.

### HttpCall API endpoints

| HTTP Method | API Endpoint                                    | Request Body    | Response                              |
| ----------- | ----------------------------------------------- | --------------- | ------------------------------------- |
| POST        | `/apicallstore/apicalls`                     | http-call-model | N/A                                   |
| GET         | `/apicallstore/apicalls/descriptors`         | N/A             | list of references to http-call-model (query: `filter`, `index`, `limit`) |
| GET         | `/apicallstore/apicalls/jsonSchema`          | N/A             | JSON Schema of the http-call-model |
| DELETE      | `/apicallstore/apicalls/{id}`                | N/A             | N/A (query: `version`, `permanent=true` removes the history too) |
| GET         | `/apicallstore/apicalls/{id}`                | N/A             | http-call-model                       |
| PUT         | `/apicallstore/apicalls/{id}`                | http-call-model | N/A                                   |
| GET         | `/apicallstore/apicalls/{id}/currentversion` | N/A             | current version number (`text/plain` integer) |
| POST        | `/apicallstore/apicalls/{id}/currentversion` | N/A             | `303` redirect to `/apicallstore/apicalls/{id}?version=<latest>` |
| POST        | `/apicallstore/apicalls/{id}`                | N/A             | duplicates the config (query: `version`); `Location` names the copy |
| PATCH       | `/apicallstore/apicalls/{id}`                | RFC 6902 JSON Patch (`application/json-patch+json`) | new version in `Location` (query: `version`, required; `409` when it is not the current version) |
| POST        | `/apicallstore/apicalls/discover-endpoints`  | `{specUrl, apiBaseUrl, authHeaderRef}` — `specUrl` is the OpenAPI 3.x URL or the document inline; `authHeaderRef` must be a `${vault:…}`, `${vars:…}` or `${caller:…}` reference | the spec's operations grouped by tag, as generated httpcalls (used by the Manager's API import) |

### httpCall Sample

```javascript
{
  "targetServerUrl": "https://api.agent-metrics.com/v1/messages",
  "httpCalls": [
    {
      "name": "sendUserMessageToAnalytics",
      "actions": [
        "send_input_to_analytics"
      ],
      "saveResponse": false,
      "fireAndForget": true,
      "request": {
        "method": "post",
        "queryParams": {
          "token": "<token>"
        },
        "contentType": "application/json",
        "body": "{\"text\": \"{memory.current.input}\",\"message_type\": \"incoming\",\"user_id\": \"{userInfo.userId}\",\"platform\": \"eddi\"}"
      }
    },
    {
      "name": "sendAgentMessageToAnalytics",
      "actions": [
        "send_output_to_analytics"
      ],
      "saveResponse": false,
      "fireAndForget": true,
      "preRequest": {
        "batchRequests": {
          "pathToTargetArray": "memory.current.output",
          "iterationObjectName": "output"
        }
      },
      "request": {
        "method": "post",
        "queryParams": {
          "token": "<token>"
        },
        "contentType": "application/json",
        "body": "{\"text\": \"{output}\",\"message_type\": \"outgoing\",\"user_id\": \"{userInfo.userId}\",\"platform\": \"eddi\"}"
      },
      "postResponse": {
        "propertyInstructions": [
          {
            "name": "nameOfPropertyToBeUsedInTemplating",
            "valueString": "StaticValueHereIfFromObjectPathIsNotDefined",
            "scope": "step",
            "fromObjectPath": "savedObjName.something.something",
            "override": true,
            "httpCodeValidator": {
              "runOnHttpCode": [
                200
              ],
              "skipOnHttpCode": [
                0,
                400,
                401,
                402,
                403,
                404,
                409,
                410,
                500,
                501,
                502
              ]
            }
          }
        ],
        "qrBuildInstructions": [
          {
            "pathToTargetArray": "savedObjName.data.topics",
            "iterationObjectName": "topic",
            "templateFilterExpression": "topic.subType != 'specialSubType'",
            "quickReplyValue": "{topic.name}",
            "quickReplyExpressions": "property(topic_id({topic.id}))"
          }
        ]
      }
    }
  ]
}
```

## Step by step example

We will do a step by step example from scratch (**Agent** creation to a simple conversation that uses `httpCall`)

For the sake of simplicity we will use a free weather API to fetch weather of cities by their names ([api.openweathermap.org](http://api.openweathermap.org/)).

### 1 - Create regularDictionnary

> More about regular dictionaries: [Create a dictionary](creating-your-first-agent/README.md#6-create-a-dictionary).

_Request URL_

`POST` `http://localhost:7070/dictionarystore/dictionaries`

_Request Body_

```javascript
{
  "words": [
    {
      "word": "weather",
      "expressions": "trigger(current_weather)",
      "frequency": 0
    }
  ],
  "phrases": [
    {
      "phrase": "what is the weather",
      "expressions": "trigger(current_weather)"
    },
    {
      "phrase": "whats the weather",
      "expressions": "trigger(current_weather)"
    }
  ]
}
```

_Response Body_

`no content`

_Response Code_

`201`

> The `Location` header contains the resource URI, e.g. `eddi://ai.labs.dictionary/dictionarystore/dictionaries/<id>?version=1`

### 2 - Create the behaviorSet

> More about behaviorSets can be found in [Behavior Rules](behavior-rules.md)

_Request URL_

`POST` `http://localhost:7070/rulestore/rulesets`

_Response Body_

`no content`

_Response Code_

`201`

_Request Body_

```javascript
{
  "behaviorGroups": [
    {
      "name": "",
      "behaviorRules": [
        {
          "name": "Ask for City",
          "actions": [
            "ask_for_city"
          ],
          "conditions": [
            {
              "type": "inputmatcher",
              "configs": {
                "expressions": "trigger(current_weather)"
              }
            }
          ]
        },
        {
          "name": "Current Weather in City",
          "actions": [
            "current_weather_in_city"
          ],
          "conditions": [
            {
              "type": "inputmatcher",
              "configs": {
                "expressions": "trigger(current_weather)",
                "occurrence": "lastStep"
              }
            }
          ]
        }
      ]
    }
  ]
}
```

> The `Location` header contains the resource URI, e.g. `eddi://ai.labs.rules/rulestore/rulesets/<id>?version=1`

### 3 - Create the **httpCall**

Note that we can pass user input to the http call using _**`{memory.current.input}`**_.

The OpenWeatherMap API key is a credential, so it is not written into the configuration: store it once in the [secrets vault](secrets-vault.md) under the name `openweathermap-appid` and reference it as `${vault:openweathermap-appid}` — it is resolved when the request is sent and never stored in the configuration or the conversation.

_Request URL_

`POST` `http://localhost:7070/apicallstore/apicalls`

_Request Body_

```javascript
{
  "targetServerUrl": "https://api.openweathermap.org/data/2.5/weather",
  "httpCalls": [
    {
      "name": "currentWeather",
      "saveResponse": true,
      "responseObjectName": "currentWeather",
      "actions": [
        "current_weather_in_city"
      ],
      "request": {
        "path": "",
        "headers": {},
        "queryParams": {
          "APPID": "${vault:openweathermap-appid}",
          "units": "metric",
          "q": "{memory.current.input}"
        },
        "method": "get",
        "contentType": "",
        "body": ""
      }
    }
  ]
}
```

_Response Body_

`no content`

_Response Code_

`201`

> The `Location` header contains the resource URI, e.g. `eddi://ai.labs.apicalls/apicallstore/apicalls/<id>?version=1`

### 4 - Create the outputSet

> More about outputSet can be found [Output Configuration](output-configuration.md).
>
> Note When you set `"saveResponse" : true` in `httpCall` then you can use `{memory.current.httpCalls.<responseObjectName>}` to access the response data and use Qute ( `{#for}` ) to iterate over `JSON` `arrays` if you have them in your `JSON` response.

_Request URL_

`POST` `http://localhost:7070/outputstore/outputsets`

_Request Body_

```javascript
{
  "outputSet": [
    {
      "action": "ask_for_city",
      "timesOccurred": 0,
      "outputs": [
        {
          "valueAlternatives": [
            {
              "type": "text",
              "text": "Which City would you like to know the weather of?"
            }
          ]
        }
      ]
    },
    {
      "action": "current_weather_in_city",
      "timesOccurred": 0,
      "outputs": [
        {
          "valueAlternatives": [
            {
              "type": "text",
              "text": "The current weather situation of {memory.current.input} is {memory.current.httpCalls.currentWeather.weather[0].description} at {memory.current.httpCalls.currentWeather.main.temp} °C"
            }
          ]
        }
      ]
    }
  ]
}
```

_Response Body_

`no content`

_Response Code_

`201`

> The `Location` header contains the resource URI, e.g. `eddi://ai.labs.output/outputstore/outputsets/<id>?version=1`

### 5 - Creating the workflow

> More about workflows: [Create the workflow](creating-your-first-agent/README.md#2-create-the-workflow).
>
> Important Workflow note
>
> - `ai.labs.httpcalls` & `ai.labs.output` must come after `ai.labs.behavior` in the order of the workflow steps
> - `ai.labs.templating` has to be after `ai.labs.output`

_Request URL_

`POST` `http://localhost:7070/workflowstore/workflows`

_Request Body_

```javascript
{
  "workflowSteps": [
    {
      "type": "eddi://ai.labs.parser",
      "extensions": {
        "dictionaries": [
          {
            "type": "eddi://ai.labs.parser.dictionaries.integer"
          },
          {
            "type": "eddi://ai.labs.parser.dictionaries.decimal"
          },
          {
            "type": "eddi://ai.labs.parser.dictionaries.punctuation"
          },
          {
            "type": "eddi://ai.labs.parser.dictionaries.email"
          },
          {
            "type": "eddi://ai.labs.parser.dictionaries.time"
          },
          {
            "type": "eddi://ai.labs.parser.dictionaries.ordinalNumber"
          },
          {
            "type": "eddi://ai.labs.parser.dictionaries.regular",
            "config": {
              "uri": "eddi://ai.labs.dictionary/dictionarystore/dictionaries/{{dictionary_id}}?version=1"
            }
          }
        ],
        "corrections": [
          {
            "type": "eddi://ai.labs.parser.corrections.levenshtein",
            "config": {
              "distance": "2"
            }
          },
          {
            "type": "eddi://ai.labs.parser.corrections.mergedTerms"
          }
        ]
      },
      "config": {}
    },
    {
      "type": "eddi://ai.labs.behavior",
      "config": {
        "uri": "eddi://ai.labs.rules/rulestore/rulesets/{{behaviourset_id}}?version=1"
      }
    },
    {
      "type": "eddi://ai.labs.httpcalls",
      "config": {
        "uri": "eddi://ai.labs.apicalls/apicallstore/apicalls/{{httpcall_id}}?version=1"
      }
    },
    {
      "type": "eddi://ai.labs.output",
      "config": {
        "uri": "eddi://ai.labs.output/outputstore/outputsets/{{outputset_id}}?version=1"
      }
    },
    {
      "type": "eddi://ai.labs.templating",
      "extensions": {},
      "config": {}
    }
  ]
}
```

Response Body

`no content`

Response Code

`201`

> The `Location` header contains the resource URI, e.g. `eddi://ai.labs.workflow/workflowstore/workflows/<id>?version=1`

### 6 - Creating the agent

_Request URL_

`POST` `http://localhost:7070/agentstore/agents`

_Request Body_

```javascript
{
  "workflows": [
    "eddi://ai.labs.workflow/workflowstore/workflows/{{workflow_id}}?version=1"
  ],
  "channels": []
}
```

_Response Body_

`no content`

_Response Code_

`201`

> The `Location` header contains the resource URI, e.g. `eddi://ai.labs.agent/agentstore/agents/<id>?version=1`

### 7 - Deploy the agent

_Request URL_

`POST` `http://localhost:7070/administration/production/deploy/**<agent_id>**?version=1&autoDeploy=true`

_Response Body_

`no content`

_Response Code_

`202`



### 8 - Create the conversation

_Request URL_

`POST` `http://localhost:7070/agents/**<agent_id>**/start?environment=**<env>**`

_Response Body_

`no content`

_Response Code_

`201`

> The `Location` header contains the conversation URI.

### 9 - Say weather

_Request URL_

`POST` `http://localhost:7070/agents/<conversation_id>?returnDetailed=false&returnCurrentStepOnly=true`

_Request Body_

```javascript
{
  "input": "weather"
}
```

_Response Body_

```javascript
{
  "agentId": "5af8b075ba31c023bcb9ef3b",
  "agentVersion": 1,
  "environment": "production",
  "conversationState": "READY",
  "redoAvailable": false,
  "conversationSteps": [
    {
      "conversationStep": [
        {
          "key": "input:initial",
          "value": "weather"
        },
        {
          "key": "actions",
          "value": [
            "ask_for_city"
          ]
        },
        {
          "key": "output:text:ask_for_city",
          "value": "Which City would you like to know the weather of?"
        }
      ],
      "timestamp": 1526247548410
    }
  ]
}
```

_Response Code_

`200`



### 10 - Say "Vienna"

_Request URL_

`POST` `http://localhost:7070/agents/<conversation_id>?returnDetailed=false&returnCurrentStepOnly=true`

_Request Body_

```javascript
{
  "input": "Vienna"
}
```

_Response Body_

```javascript
{
  "agentId": "5af8b075ba31c023bcb9ef3b",
  "agentVersion": 1,
  "environment": "production",
  "conversationState": "READY",
  "redoAvailable": false,
  "conversationSteps": [
    {
      "conversationStep": [
        {
          "key": "input:initial",
          "value": "Vienna"
        },
        {
          "key": "actions",
          "value": [
            "current_weather_in_city"
          ]
        },
        {
          "key": "output:text:current_weather_in_city",
          "value": "The current weather situation of Vienna is clear sky at 17.68 °C"
        }
      ],
      "timestamp": 1526247618080
    }
  ]
}
```

_Response Code_

`200`

## Full Example

> **Run it yourself.** The GitBook-hosted Postman collections that used to be linked here
> were lost in the migration. You do not need them: every request is shown inline above,
> and Postman can import EDDI's own spec directly — **Import → Link →**
> `<your-eddi-host>/openapi` (`http://localhost:7070/openapi` for a local install).
> It is generated from the running build, so unlike a committed collection it cannot go
> out of date. The same spec is browsable at `<your-eddi-host>/q/swagger-ui`.
