# Connections — one credential model for every outbound call

> A **connection** describes *how to authenticate to one external system*. Any
> outbound configuration references it as `${connection:name}`, and EDDI resolves
> it to a credential **per request** — which is what lets the same model cover an
> org-wide API key and each end user's own OAuth grant.

**Contents:** [Why](#why) · [Quick start](#quick-start) · [The model](#the-model) ·
[Where a reference may appear](#where-a-reference-may-appear) ·
[Enabling connections](#enabling-connections) · [Per-user accounts](#per-user-accounts) ·
[Dedicated mailboxes](#dedicated-mailboxes-mailbox) ·
[Refresh, and what happens when it fails](#refresh-and-what-happens-when-it-fails) ·
[Rotating the key that holds them](#rotating-the-key-that-holds-them) ·
[Export and import](#export-and-import) · [Security rules](#security-rules) · [Metrics](#metrics) ·
[Limitations](#limitations)

---

## Why

Before connections, EDDI had **five independent credential-resolution
implementations** — httpcalls, the MCP client, the A2A client, the
model/embedding/vector-store factories, and Slack — each with its own
`apiKey`-shaped field and its own `globalVariableResolver → secretResolver`
snippet. Adding OAuth to each separately is a five-times problem with five
refresh-concurrency bugs.

More concretely, three things were impossible:

| Want | Before |
| --- | --- |
| An org-wide Amplitude key + secret | Worked, but you had to vault a pre-base64-encoded blob because nothing encoded for you |
| Jira through Atlassian's hosted MCP server | Impossible — static Bearer only |
| Google Drive, each user seeing only their own files | Impossible — no per-user credential dimension existed |

---

## Quick start

### A static API key

```http
POST /connectionstore/connections
{
  "name": "amplitude",
  "description": "Org-wide analytics key",
  "authType": "STATIC",
  "binding": "SERVICE",
  "staticAuth": {
    "headerName": "Authorization",
    "valueTemplate": "Bearer ${vault:amplitude-key}"
  },
  "baseUrlAllowlist": ["https://amplitude.com"]
}
```

Then reference it from an httpcall **header**:

```json
"headers": { "Authorization": "${connection:amplitude}" }
```

### HTTP Basic

EDDI does the base64, which is the point of `BASIC` existing as a type — a
pre-encoded `user:pass` cannot be rotated field by field, cannot be read back to
check which account it belongs to, and hides a password inside something that
does not look like one.

```json
{
  "name": "jira",
  "authType": "BASIC",
  "binding": "SERVICE",
  "staticAuth": { "headerName": "Authorization", "username": "svc@example.com", "passwordRef": "${vault:jira-api-token}" },
  "baseUrlAllowlist": ["https://your-domain.atlassian.net"]
}
```

### An OAuth service account

```json
{
  "name": "atlassian-service",
  "authType": "OAUTH2_CLIENT_CREDENTIALS",
  "binding": "SERVICE",
  "oauth": {
    "tokenUrl": "https://auth.atlassian.com/oauth/token",
    "clientId": "…",
    "clientSecret": "${vault:atlassian-client-secret}",
    "scopes": ["read:jira-work"],
    "clientAuthMethod": "client_secret_basic"
  },
  "baseUrlAllowlist": ["https://api.atlassian.com"]
}
```

The first call mints the grant; there is no human step.

### A service account that signs instead of sending a secret

Some providers authenticate a service account by a **signed assertion** rather than a
client secret — RFC 7523's JWT bearer grant. Google service accounts are the common
case. EDDI signs a short-lived RS256 JWT with a vaulted private key and exchanges it
at the token endpoint; the key itself never leaves the process.

```json
{
  "name": "google-drive-sa",
  "authType": "OAUTH2_JWT_BEARER",
  "binding": "SERVICE",
  "oauth": {
    "tokenUrl": "https://oauth2.googleapis.com/token",
    "privateKey": "${vault:google-sa-key}",
    "scopes": ["https://www.googleapis.com/auth/drive.readonly"]
  },
  "baseUrlAllowlist": ["https://www.googleapis.com"]
}
```

`privateKey` names **one** vault entry holding either an unencrypted PKCS#8 PEM
(`-----BEGIN PRIVATE KEY-----`) RSA key of at least 2048 bits, or the **whole Google
service-account JSON key file** exactly as the console downloads it. From a key file
EDDI reads `private_key`, `client_email` (the issuer, when `clientId` is not set) and
`private_key_id` (the `kid` header, when `privateKeyId` is not set). Its `token_uri`
is deliberately **ignored**: where an assertion is sent is decided by `oauth.tokenUrl`
and the [credential-endpoint allowlist](#two-allowlists-and-why-they-are-separate),
never by the secret. Store the file with `PUT /secretstore/secrets/{tenantId}/{keyName}`
and the JSON as the value.

| Field | Meaning |
| --- | --- |
| `oauth.tokenUrl` | Required. The assertion's audience too, unless `audience` is set. Must be on the credential-endpoint allowlist, like any token endpoint |
| `oauth.privateKey` | Required, a `${vault:…}` reference — never a pasted key |
| `oauth.clientId` | The service account's email, used as `iss` and `sub`. Optional with a JSON key file; when both are present they must agree, or the call is refused before anything is signed |
| `oauth.privateKeyId` | Optional `kid` header |
| `oauth.audience` | Optional `aud` claim; defaults to `tokenUrl` |
| `oauth.scopes` | Space-joined into the `scope` claim. Google requires at least one |

The assertion carries `iss`, `sub = iss`, `aud`, `scope`, `iat`, `nbf`, a unique `jti`
and an `exp` **five minutes** after `iat` (Google refuses more than an hour). It is
sent as `grant_type=urn:ietf:params:oauth:grant-type:jwt-bearer&assertion=…` with no
client authentication: the signature is the proof. The resulting access token goes
through the same grant cache and single-flight as `client_credentials` — minted on
first use, sealed in the vault, served until shortly before it expires, then minted
again — so httpcalls, MCP, A2A, ingestion and the mail transports gain it without
change. When Google Drive or Microsoft Graph refuses a stored token earlier (`401`), it is
dropped and the call is tried once with a new one, unless the token is less than a minute
old. Every other caller (httpcalls, MCP, A2A, the IMAP and SMTP logins, channels) reports the
refusal and keeps the token until it expires. A rejected assertion (`invalid_grant`, e.g. a revoked key or a skewed clock)
marks the grant `REFRESH_FAILED`, and the next call simply mints again.

`OAUTH2_JWT_BEARER` is `SERVICE`-bound only. Without domain-wide delegation the
account sees only what has been shared with it; acting **as** a Workspace user is a
separate capability. Fields of the other flows — `clientSecret`, `authorizationUrl`,
`extraAuthParams`, `certificateThumbprint` — are refused at save time rather than
ignored.

### An app that authenticates with a certificate (`private_key_jwt`)

`OAUTH2_CLIENT_CREDENTIALS` and `OAUTH2_AUTHORIZATION_CODE` can prove the client with a
signed assertion instead of a client secret — RFC 7523 §2.2, OpenID Connect
`private_key_jwt`. Microsoft Entra calls this an app registration with a certificate
credential; the provider holds only the public half, so there is no shared secret to
leak.

```json
{
  "name": "graph",
  "authType": "OAUTH2_CLIENT_CREDENTIALS",
  "binding": "SERVICE",
  "oauth": {
    "tokenUrl": "https://login.microsoftonline.com/{tenant-id}/oauth2/v2.0/token",
    "clientId": "11111111-2222-3333-4444-555555555555",
    "clientAuthMethod": "private_key_jwt",
    "privateKey": "${vault:graph-app-key}",
    "certificateThumbprint": "AB:CD:…",
    "certificateThumbprintHeader": "x5t#S256",
    "clientAssertionAlgorithm": "PS256",
    "scopes": ["https://graph.microsoft.com/.default"]
  },
  "baseUrlAllowlist": ["https://graph.microsoft.com"]
}
```

Every token request — the client-credentials mint, the authorization-code exchange and
each refresh — then carries `client_id`,
`client_assertion_type=urn:ietf:params:oauth:client-assertion-type:jwt-bearer` and a
`client_assertion` freshly signed for that request: `iss = sub = clientId`,
`aud = tokenUrl`, a unique `jti`, `nbf`, and a five-minute `exp`. No `Authorization`
header and no `client_secret` are sent.

* **`clientAuthMethod`** is the existing field, now with a third value. The default stays
  `client_secret_basic`, so every existing connection is unchanged.
* **`privateKey`** replaces `clientSecret` — exactly one of the two may be set; a client
  secret left beside a private key is refused, because it would read as the credential
  in use and never be sent.
* **`certificateThumbprint`** is the thumbprint of the certificate registered at the
  provider, as hex (colons and spaces allowed, as portals and `openssl x509 -fingerprint`
  show it) or base64url. It is public. Name the digest when you compute it, because
  `openssl` defaults to SHA-1: `openssl x509 -in cert.pem -noout -fingerprint -sha256` for
  `x5t#S256`, `-sha1` for `x5t`. **`certificateThumbprintHeader`** picks the JOSE
  header: `x5t#S256` (SHA-256, the default and the header Entra's certificate-credentials
  page documents) or `x5t` (SHA-1, still accepted by Entra and AD FS). The digest length
  must match the header — a SHA-1 thumbprint under `x5t#S256` is refused at save time with
  a message saying so. Leave the thumbprint out for a provider that identifies the key by
  `privateKeyId` (`kid`) instead.
* **`clientAssertionAlgorithm`** picks how the assertion is signed: `RS256`
  (RSASSA-PKCS1-v1_5 with SHA-256, the default) or `PS256` (RSASSA-PSS with SHA-256,
  MGF1 with SHA-256 and a 32-byte salt, as RFC 7518 §3.5 defines it). Both use the same
  RSA key of at least 2048 bits, so switching needs no new certificate. Leaving the field
  out, or `null`, means `RS256`, so existing connections sign as before. Any other value
  is refused at save time, and so is `PS256` on a connection that signs no client
  assertion (a client-secret flow, or `OAUTH2_JWT_BEARER`, whose grant assertion is
  always `RS256`). Microsoft Entra's
  [certificate-credentials page](https://learn.microsoft.com/en-us/entra/identity-platform/certificate-credentials)
  (updated 2026-12-05) names `PS256` with PSS padding for the client assertion, while its
  client-credentials page still shows an `RS256` sample. A new Entra connection made from
  the Manager's template therefore starts on `PS256`; an existing one keeps `RS256` until
  someone changes it. If a tenant refuses one algorithm with an error naming it, switch to
  the other. Both are RSA, so neither is post-quantum safe; no identity provider we know
  of accepts an ML-DSA assertion yet. [Cryptography → OAuth client assertions](cryptography.md#oauth-client-assertions)
  **Mixed versions:** a build from before this field existed drops it when it reads and writes a
  connection back, or imports an archive holding one, so the connection comes back on `RS256`.
  Do not edit or import PS256 connections with a pre-upgrade server or Manager; after a rollback
  or a mixed-version window, check that each PS256 connection still says `PS256` and set it again
  if not.
  has the threat model.
* **The key size.** Any RSA key of at least 2048 bits signs; below 3072 bits EDDI logs a
  WARN once per connection. To refuse shorter keys, set
  `eddi.connections.jwt.min-rsa-bits=3072` ([Configuration Reference](configuration-reference.md)).
  It applies to every signed assertion, Google service-account keys included, and Google
  issues those as RSA-2048, so raise it only where none is in use. For a certificate you
  generate yourself, choose the size when you create it
  (`openssl req -x509 -newkey rsa:3072 -nodes -keyout key.pem -out cert.pem -days 365 -subj "/CN=eddi"`;
  OpenSSL 3 writes `key.pem` as the unencrypted PKCS#8 the vault expects). Entra's
  certificate-credentials page states no key size, so check that your tenant accepts it.

The Manager's **New connection** dialog offers both shapes as templates
("Google service account (JSON key)", "Microsoft Entra app with a certificate"). They
are JSON files under `ui/manager/src/lib/connection-presets/`, not code — a template
only pre-fills the form, and the document it produces is validated like any other. The
Entra template sets `clientAssertionAlgorithm` to `PS256` and the thumbprint header to
`x5t#S256`.

### An S/MIME signing certificate

`SMIME_SIGNING` is the one connection type that authenticates nothing over the network: it holds the certificate and
private key an [email integration](email-integration.md#smime-signing) signs its outgoing mail with. Nothing is sent to
a server — the key signs inside EDDI, and only the public certificate travels in the signature.

```json
{
  "name": "agent-smime",
  "authType": "SMIME_SIGNING",
  "binding": "SERVICE",
  "smimeSigning": {
    "certificate": "${vault:agent-smime-p12}",
    "password": "${vault:agent-smime-password}"
  },
  "baseUrlAllowlist": ["smtp://smtp.office365.com:587"]
}
```

- `smimeSigning.certificate` is a `${vault:…}` reference to either a **PKCS#12 keystore, base64-encoded**, or **PEM
  text** with the private key (PKCS#8, PKCS#1 or SEC1, optionally encrypted) followed by the certificate chain.
  `smimeSigning.password` (optional, also a reference) unlocks the keystore or an encrypted key. Literals are refused,
  as for every secret-bearing field. PEM text keeps its line breaks: in the Manager's **Add Secret** dialog (and
  the S/MIME form's "Create new secret") pasting a multi-line value switches the field to a text area, or tick
  **Multi-line value**; over REST send the value with its `\n`s.
- `binding` is `SERVICE` only: the certificate belongs to a mailbox, and the email transport uses it outside any
  conversation.
- `baseUrlAllowlist` names the **SMTP relays** whose mail it may sign (`smtps://<host>` or `smtp://<host>:587`); an
  http origin is refused. The vault secrets behind it are held to their own `allowedHosts` with that relay as the
  destination, exactly as a mail login's password is. Agent grants (`allowedAgents`) do not apply: no agent resolves
  this connection.
- It is resolved **only** by the email transport (`emailControl.smime.connection`). Every other path —
  `${connection:…}` in an HTTP call, an MCP server, a mail login, XOAUTH2 — refuses it with `UNSUPPORTED_PLACEMENT`,
  so the key can never leave as a header.
- Whether the certificate fits the mailbox (address, key usages, expiry, chain) is checked by the integration that names
  it, at save time and daily — see [S/MIME signing](email-integration.md#smime-signing). Ship the intermediate
  certificates with the leaf; the root may be left out (the usual `.p12` of an S/MIME-only CA): such a chain signs, with
  a warning, because whether to trust the root is each recipient's decision. Prefer a **signing-only** certificate
  (no `keyEncipherment`): EDDI cannot read mail encrypted to it.

### Per-end-user OAuth

```json
{
  "name": "google-drive",
  "authType": "OAUTH2_AUTHORIZATION_CODE",
  "binding": "PER_USER",
  "oauth": {
    "authorizationUrl": "https://accounts.google.com/o/oauth2/v2/auth",
    "tokenUrl": "https://oauth2.googleapis.com/token",
    "clientId": "…",
    "clientSecret": "${vault:google-client-secret}",
    "scopes": ["https://www.googleapis.com/auth/drive.readonly"],
    "extraAuthParams": { "access_type": "offline", "prompt": "consent" }
  },
  "baseUrlAllowlist": ["https://www.googleapis.com", "https://drive.googleapis.com"]
}
```

Each user links their own account once (see [below](#per-user-accounts)).

### A credential the caller hands over

For a platform that has already authenticated the user and passes their own
credential inward on every request. EDDI stores nothing — the connection says only
which header the credential goes in and where it may be sent.

```json
{
  "name": "acme",
  "authType": "STATIC",
  "binding": "CALLER_SUPPLIED",
  "staticAuth": { "headerName": "x-api-key" },
  "baseUrlAllowlist": ["https://api.example.com"]
}
```

Note the absence of `valueTemplate`: the caller supplies the value, so a stored one
is refused at save time rather than left to race theirs. `username` and
`passwordRef` are refused for the same reason, and `authType` must be `STATIC` —
there is nothing for EDDI to encode, exchange or refresh.

**The caller must be authenticated to EDDI.** The header is read only from a
request with a verified identity; an anonymous request has it dropped, with a
warning, so that an unauthenticated caller can never make EDDI spend a credential
on its behalf. With `authorization.enabled=false` (the shipped default) every
caller is anonymous, so a `CALLER_SUPPLIED` connection could save and then refuse
every call. It is therefore refused at the write boundary with a **400** naming
`authorization.enabled`, exactly as a `PER_USER` connection is, and a stored one
is reported by the startup guard.

The caller attaches it per request, once per connection:

```
X-EDDI-Connection-Credential: acme key-id:secret
```

The connection name runs up to the first space; everything after it is the whole
header value to send, so a value containing spaces (`Bearer abc`) needs no escaping.

**Why choose this over a service key.** Authority, not convenience. An agent holding
one org-wide key can reach everything that key can, and only the agent's own
reasoning stands between a user and data they should not see. A caller-supplied
credential makes the target platform's authorization the boundary — the agent cannot
do what the user cannot do — without EDDI modelling that platform's permissions at
all.

**It is not `${caller:token}`.** That relays EDDI's *own* credential, and only ever
back to the origin the caller addressed. This carries a credential for a different
system entirely, to wherever `baseUrlAllowlist` permits. The same-origin rule on
`${caller:token}` stays exactly as strict as it is; do not read this as loosening it.

**It is not a client-supplied principal either.** EDDI derives no identity from the
credential and looks nothing up by it. The credential authenticates at the target or
it does not — which is why this binding needs no verified principal, and works in the
common topology where an integrating backend calls EDDI as one service account with
each end user's key attached.

**Fail closed, including on resume.** A request that carries no credential for the
connection is refused (`NO_CALLER_CREDENTIAL`, HTTP 400) rather than sent
unauthenticated. That includes
`POST /agents/{conversationId}/resume`: the credential lives for one request and does
not survive a HITL pause, so the system releasing an approved tool call must attach it
again. Where approvals surface in the integrating platform's own UI — and its backend
makes the resume call — this is the request it was already going to send.

**Not in a group discussion other people take part in.** In a turn that answers into
such a discussion the connection is refused (`NO_VERIFIED_PRINCIPAL`), as a `PER_USER`
connection is, even when the request carried the credential: what the others wrote
steers the call, and they read its result. A discussion whose participants cannot be
read counts as one. When the agent called an `httpcalls` tool, the refusal comes back
to it as that tool's error, with the reason, and the turn goes on. A call that a
behavior rule triggers fails its turn like any other failed call. Only where the
refusal itself reaches a REST caller is it
[HTTP 409](#when-a-refusal-escapes-to-a-rest-caller). The person can ask in a private chat with the agent, or an
administrator binds the connection to `SERVICE`. See
[Group Conversations](group-conversations.md#discussions-other-people-take-part-in).

**Withheld from discovery.** An MCP `initialize`/`tools/list` handshake or an A2A
agent-card fetch is cached and replayed for every conversation that follows, so a
`CALLER_SUPPLIED` connection resolves to nothing there. Whichever caller happened to
trigger the handshake would otherwise pin their credential, and their permissions,
onto everybody after them — the same rule `PER_USER` follows.

`binding` and `authType` constrain each other in **both** directions, and both
rules are enforced at save time. `PER_USER` requires
`OAUTH2_AUTHORIZATION_CODE`, because nothing else produces a grant per end user.
`OAUTH2_AUTHORIZATION_CODE` equally requires `PER_USER` (or `MAILBOX`, below) — the flow files its
grant under whoever completed the consent screen, so a `SERVICE`-bound one would
look for a grant under a service principal that nothing can ever create. Since
`binding` defaults to `SERVICE`, omitting it here used to produce a connection
that saved, deployed, showed a working consent screen, and then failed every call
as "not connected". Use `OAUTH2_CLIENT_CREDENTIALS` or `OAUTH2_JWT_BEARER` for a service
account; `OAUTH2_JWT_BEARER` is likewise `SERVICE`-only. The one other legal pairing is
`MAILBOX` with `OAUTH2_AUTHORIZATION_CODE`: a dedicated mailbox an administrator links for
the email channel — see [Dedicated mailboxes](#dedicated-mailboxes-mailbox).

---

## The model

| Field | Purpose |
| --- | --- |
| `name` | What `${connection:name}` refers to. Must match `^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$` — letters, digits, `.`, `_`, `-`, starting with a letter or digit, at most 64 characters, no surrounding whitespace. Refused otherwise, never trimmed: a space, `/`, `}` or `:` would make the name unreferenceable, and the `X-EDDI-Connection-Credential` header splits at the first space |
| `description` | Free text shown in the connection list |
| `authType` | `STATIC` (the default), `BASIC`, `OAUTH2_CLIENT_CREDENTIALS`, `OAUTH2_JWT_BEARER`, `OAUTH2_AUTHORIZATION_CODE` |
| `binding` | `SERVICE` (the default; one grant for everyone), `PER_USER` (the caller's own, stored), `CALLER_SUPPLIED` (the caller's own, handed over per request), or `MAILBOX` (one grant per dedicated mailbox, for the email channel only — see [Dedicated mailboxes](#dedicated-mailboxes-mailbox)) |
| `allowUnverifiedPrincipal` | `PER_USER` only. Accept a user id EDDI never authenticated, on the grounds that a front proxy did. Default `false` — see [Whose identity counts](#whose-identity-counts) |
| `staticAuth` | Header name plus a reference-only value template |
| `oauth` | Endpoints, client id, a **vaulted** client secret or private key, scopes; for `MAILBOX` also `accountCheck` (`google-gmail-profile`), required there and refused on every other binding |
| `baseUrlAllowlist` | The origins this credential may be sent to. **Required.** Bare origins (`scheme://host[:port]`) with an `http`/`https` scheme, or a mail scheme (`smtps://`, `smtp://`, `imaps://`, `imap://`) for a credential that logs in to a mail server — the system mailer's XOAUTH2 or BASIC login (`eddi.mail.smtp.connection`). A mail origin folds the port its TLS mode implies (`smtps` 465, `smtp` 587, `imaps` 993, `imap` 143), and an `https` entry for the same host does not cover it. `http://` to a loopback host (`localhost`, `127.0.0.1`, `[::1]`) is always accepted. `http://` to any other host sends the credential across the network unencrypted, so it is **refused** unless the deployment allows it — `allowPlaintextRemoteOrigins` in the [connection settings](#enabling-connections), or the `eddi.connections.allow-plaintext-remote-origins` property; see [Plaintext origins](#plaintext-origins) |
| `timeoutMs` | Token-endpoint timeout in milliseconds, **1–60000**; refused outside that range at save time. Unset means the resolver's default. The token client applies its own lower ceiling at use so the refresh lease always outlasts the request |

`binding` is the field that makes Amplitude and Google Drive the same system.
`PER_USER` is only legal with `OAUTH2_AUTHORIZATION_CODE` — a static key is the
same key for everybody however it is bound, and refusing that at write time is
better than pretending otherwise at runtime.

### Every secret is a reference

`clientSecret`, `privateKey`, `passwordRef` and every interpolated segment of a
`valueTemplate` **must** be `${vault:…}` or `${vars:…}`. A literal is refused with a 400 that
names `PUT /secretstore/secrets/{tenantId}/{keyName}`, the call that stores it in the vault.

**A `${vars:…}` here may only point at the vault.** The global variable store is
readable by every editor (`GET /variablestore/variables`), so a variable holding
the client secret itself would be the plaintext field in a different document.
For `clientSecret`, `privateKey` and `passwordRef` the variable must expand to exactly one
`${vault:…}` reference; in a `valueTemplate` it must expand to a vault reference
or to scaffolding that passes the literal-text rules below (`Bearer `, never a
key). This is checked twice: at save, where a variable that exists and holds
anything else is a 400 naming the field (a variable that does not exist yet is
let through, since the connection may be saved first), and at every use, where
`CredentialReferenceResolver` refuses the connection with `INVALID_CONFIGURATION`
instead of sending the variable's value as the credential — so changing the
variable afterwards cannot reopen the hole. Neither message quotes the value.

This is not stylistic. A plaintext key in a connection document would sit outside
the vault, outside export scrubbing, and outside `VaultGrantChecker`'s
`${vault:}` scan — one field defeating three controls. `extraAuthParams` is
checked too, since an arbitrary string map is the obvious place to paste one:
a credential-shaped **key** (`api_key`, `code_verifier`, …) is refused however it
is punctuated, a key EDDI composes itself (`redirect_uri`, `state`,
`code_challenge`, `code_challenge_method`, `client_id`, `response_type`,
`code_verifier`, `client_secret`) is refused case-insensitively, and every
**value** must be a literal of at most 512 characters with no `${…}` reference
and no credential-shaped prefix (`sk-`, `xox?-` Slack tokens, `gh?_` and `github_pat_`, `AKIA`, `eyJ`, `Bearer ` or `Basic `).

For `clientSecret`, `privateKey` and `passwordRef` the check is "the value **is** a reference",
not "contains one". A `valueTemplate` may carry literal text around its references
— that is how `Bearer ${vault:k}` gets its scheme — so its literal text is checked
too, under three rules: every `${` must be a well-formed `${vault:…}` or
`${vars:…}` reference (an unknown prefix, an empty key, an unclosed brace or a key
over 256 characters is refused rather than treated as literal text); at least one
reference must be present; and each literal segment between or around the
references is at most **32 characters** with **no run of 12 or more key
characters** (`[A-Za-z0-9_-+/=.]`). `Bearer `, `Basic `, `token=` and `SSWS ` pass;
`sk-live-abcdef${vault:unused}` is a literal key with a reference stapled on, and
it is refused with a message that quotes the literal redacted to its first four
characters.

---

## Where a reference may appear

**Headers only**, on the HTTP-templating paths — the same restriction set as
`${caller:token}`, for the same reasons.

| Placement | Result |
| --- | --- |
| httpcall **header** | ✅ Resolved per request |
| mcpcalls `apiKey` | ✅ Resolved per request (on discovery too, unless `PER_USER` — see below) |
| A2A `apiKey` | ✅ Resolved per call (same discovery rule) |
| Mail login — the system mailer (`eddi.mail.smtp.connection`) and an [email channel](email-integration.md)'s mailbox | ✅ A `BASIC` connection logs in with username and password; an OAuth connection supplies a bare access token for XOAUTH2. `CALLER_SUPPLIED`, and `PER_USER` for a mailbox, are refused (`UNSUPPORTED_PLACEMENT`). A `MAILBOX` connection logs in **only** an email channel's mailbox, with that mailbox's own grant |
| Anything else with a `MAILBOX` connection — httpcall headers, MCP, A2A, discovery, ingestion, the system mailer | ❌ Refused (`UNSUPPORTED_PLACEMENT`) before any token is fetched |
| httpcall header, but the reference comes out of a **stored value** — a vault secret whose value is itself `${connection:…}` | ❌ Refused. Write the reference in the header itself, or put it in a `${vars:…}` variable. The chat user is asked to enter their own key; the log and the task error name the header and the reason |
| httpcall path / query / body | ❌ Refused at build time |
| LLM, embedding, vector-store parameters | ❌ Refused — see [Limitations](#limitations) |

A credential in a URL or a query string is written to ingress logs, proxy logs
and browser history before the provider ever sees it. A credential in a body is
not one the provider will read. All three are refused rather than sent as literal
text and answered with an unexplained 401.

### Naming a connection is using it

A deployed agent sends a connection's credential for everyone who chats with it.
So with workspaces enforced, **deploying an agent needs use access to every
connection its configuration names** — in an API call header, an MCP server's or
an A2A agent's `apiKey`, or behind a `${vars:…}` that holds the reference. This
is the rule a channel integration and an ingestion source already apply when they
are saved. An administrator is exempt, and nothing is checked without workspace
enforcement.

A deploy that fails the rule answers **403** and lists every connection concerned
at once, in one sentence that reads the same for a connection that does not exist
and one that was not shared with you. The next step is in it: ask each connection's
owner or an administrator to share it with you (use access), or ask an
administrator to deploy. The deployment preflight
(`GET /administration/{environment}/deploy/{agentId}/preflight`) reports the same
refusal as a blocking notice (`DEPLOY_NOT_PERMITTED`) before anything is deployed.

Agents that are already deployed keep running: the check is made when somebody
deploys, and a restart redeploys with no caller to ask. After upgrading, review
deployed agents for `${connection:` references their editors were never given.
A global variable that is changed *after* a deploy to name another connection is
not seen until the next deploy.

### The value must be the reference, and nothing else

A connection supplies the **whole** header value — scheme included — so a value
that wraps text around the reference is refused with an error naming the header
and quoting the surrounding literal (redacted):

```text
"Authorization": "${connection:jira}"           ✅
"Authorization": "Bearer ${connection:jira}"    ❌ refused
```

Both halves of that used to be lost silently. Only the first reference in a value
was ever parsed and everything around it was dropped, so `Bearer ${connection:x}`
against an OAuth connection happened to work — the connection contributes its own
`Bearer ` — and the identical config against a `STATIC` connection holding a bare
token sent the token with no scheme at all. The 401 that came back named nothing.
Put the scheme in the connection's `valueTemplate`, where one connection's answer
is the same on every path that uses it.

The same rule applies to an mcpcalls or A2A `apiKey`, with the same message, so an
author who trips over it in one place reads the sentence they already know.

Two more header rules exist for the same reason — a credential must never move
without saying so:

* **The header must be named what the connection names.** A header referencing a
  connection whose `staticAuth.headerName` is `Authorization` must itself be
  called `Authorization`. Otherwise the config says `X-Jira-Auth` and the request
  carries `Authorization`, and the two disagree with nothing reporting it.
* **One credential per header name.** Two references resolving to the same header
  name, or a plain header colliding with a connection-owned one, are refused
  rather than left to iteration order — HTTP header names are case-insensitive and
  a later write replaces an earlier one silently.

**Discovery follows the binding.** The MCP `initialize` handshake and `tools/list`
— and the A2A agent-card fetch — run once per cached client and their result is
reused by every conversation that follows, so the rule is about *whose* credential
may pin a shared session, not about whether one is sent at all:

* **`SERVICE`** — the credential goes out. It is the same credential for everybody
  by definition, so there is nothing to leak and every reason to send it.
* **`PER_USER`** — nothing goes out, and the request is made unauthenticated with a
  warning naming the cause. One user's session, and their permissions, must not be
  handed to everybody after them. `${caller:token}` draws the same line.

Withholding on *every* binding is the tempting simplification and it is a
functional break rather than a safety measure: discovery goes out unauthenticated,
the server answers 401, and the agent silently has no tools at all with nothing
anywhere naming credentials. An unknown connection name still fails loudly on the
discovery path, because the alternative is another empty tool list with no
explanation.

---

## Enabling connections

The four deployment settings are changed **at runtime**, without a restart — from
the Manager's Connections page, or directly:

```http
PUT /connectionstore/settings
{
  "enabled": true,
  "publicBaseUrl": "https://eddi.example.com",
  "credentialEndpointAllowlist": ["https://auth.atlassian.com", "https://oauth2.googleapis.com"],
  "allowPlaintextRemoteOrigins": false
}
```

`GET /connectionstore/settings` answers with the **effective** values, where each
came from, the `redirectUri` to register at each OAuth provider, and warnings for
a configuration that saves cleanly but leaves part of the feature unable to work:

```json
{
  "enabled": { "value": true, "source": "STORED", "property": "eddi.connections.enabled" },
  "publicBaseUrl": { "value": "https://eddi.example.com", "source": "PINNED", "property": "eddi.connections.public-base-url" },
  "credentialEndpointAllowlist": { "value": ["https://auth.atlassian.com"], "source": "STORED", "property": "eddi.connections.credential-endpoint-allowlist" },
  "allowPlaintextRemoteOrigins": { "value": false, "source": "DEFAULT", "property": "eddi.connections.allow-plaintext-remote-origins" },
  "redirectUri": "https://eddi.example.com/connections/callback",
  "updatedAt": "2026-09-14T16:40:00Z",
  "updatedBy": "alice",
  "warnings": []
}
```

| Setting | Default | Meaning |
| --- | --- | --- |
| `enabled` | `false` | Master switch for **account linking**: the `authorize`, `callback`, `mine` and `disconnect` endpoints and the OAuth state maintenance. Off by default, matching the `openai-compat` precedent: a surface that stores refresh tokens is one somebody turns on deliberately. It does **not** stop `${connection:…}` references from resolving: a `STATIC` or `BASIC` connection, or an OAuth connection whose grant is already stored, keeps working with it off. To stop a connection being used, delete it. |
| `publicBaseUrl` | none | EDDI's own public origin. The OAuth `redirect_uri` is built from it, and the provider matches that **exactly** — so it is configured rather than derived from an inbound request, where a `Host` header could steer it. |
| `credentialEndpointAllowlist` | empty | Origins a **client secret** may be sent to. Empty means no OAuth connection resolves. See [Two allowlists](#two-allowlists-and-why-they-are-separate). |
| `allowPlaintextRemoteOrigins` | `false` | See [Plaintext origins](#plaintext-origins). |

A `null` or absent field **unsets** the stored value, and its default applies.
Every default fails closed.

### Who may change them, and pinning

The endpoint is `eddi-admin` only — the role that already writes connections and
the vault. It is deliberately **absent** from the MCP tools, from the Platform
Operator's write scope, from agent export and import, and from Agent Sync: it is
deployment topology, and an LLM must never be able to widen where a client secret
may go.

These settings used to be properties only, on the argument that an *operator*, not
an administrator, approves where a client secret may go. That separation does not
hold anywhere else: an administrator writes the vault, and an httpcall header can
already send any `${vault:…}` value to any host. So the restart bought no
protection against an administrator.

A deployment that genuinely does separate the two roles still can. **Setting a
property — or its environment variable — pins that value:**

```properties
eddi.connections.enabled=true
eddi.connections.public-base-url=https://eddi.example.com
eddi.connections.credential-endpoint-allowlist=https://auth.atlassian.com,https://oauth2.googleapis.com
eddi.connections.allow-plaintext-remote-origins=false
```

A pinned value wins over the stored one, reads as `"source": "PINNED"`, and a `PUT`
that would **change** it answers **409** naming the property. Restating the pinned
value, or leaving the field out, is accepted — so a settings page can send back what
it read. A pinned value is **never copied into the store**: removing the property
later falls back to whatever an administrator stored, not to a silent copy of the
old pin.

Because that stored value would come back, it is **never invisible**: a pinned setting
whose stored value differs carries it as `shadowedStoredValue`, and the response adds a
warning. Removing a restrictive pin in front of a permissive stored value is exactly the
change that needs to be seen before it is made.

**Writes need a verified identity.** `@RolesAllowed` is a no-op while
`authorization.enabled=false` — the way the shipped compose files run — so outside dev and
test a `PUT` without OIDC is refused with **403**. Before these settings were writable, an
anonymous caller on such a deployment could not approve a credential endpoint at all, and
the endpoint must not quietly hand them that. Pin the values with their properties, enable
OIDC, or accept unauthenticated writes deliberately with
`eddi.connections.settings.allow-unauthenticated-writes=true`. Reading stays open — none of
the values is a secret.

**Turning connections on at runtime runs the startup report.** The guard's report on stored
connections the deployment cannot honour (below) is made at boot only when the feature is
already on. A `PUT` that switches it on makes the same report then, rather than leaving it
until the next restart.

### Validation, and when a change takes effect

A `PUT` is validated where the administrator making it can see the answer:

| Refused with 400 | Why |
| --- | --- |
| a `publicBaseUrl` that is not a bare https origin | `startsWith("https://")` accepts a path, query, fragment and userinfo — each produces a redirect URI the provider will not match, and the failure surfaces as a user-facing OAuth error rather than a config problem. The scheme is compared case-insensitively. Dev and test also accept `http://localhost[:port]` and `http://127.0.0.1[:port]` — loopback only, and still a bare origin. |
| a `credentialEndpointAllowlist` entry that is not a bare origin | It would never match a token URL, and would look like an approval. Entries are canonicalised (lower-cased, default port folded) and de-duplicated. |
| a `credentialEndpointAllowlist` entry that is plaintext `http://` to a remote host | A token or authorization endpoint must be `https` — or `http` on loopback — before a client secret is sent to it, so such an entry could never approve anything. |

The change applies **immediately** on the instance that took the write, and on
every other instance within **five seconds** (stored settings are cached that long,
because they are read on hot paths). If the store cannot be read, an instance keeps
the values it last read; before its first successful read, only pinned values and
defaults apply — so connections stay off unless `eddi.connections.enabled` is pinned.

A **pinned** `public-base-url` that is not a bare https origin still **refuses the
boot** — it is operator configuration, and a restart is the only way to change it.
A **missing** base URL no longer does: every connection type except per-user OAuth
works without one, so `ConnectionStartupGuard` logs a warning and
`POST /connections/{name}/authorize` answers **400** naming the setting until it
is set.

### The states the guard reports rather than refuses

These are read from what is actually **stored**, because the dangerous state is
"somebody created this connection on a deployment that cannot honour it" and no
configuration property records that. Each is logged at ERROR and named on the
console; none of them stops the boot.

| Reported at boot | What happens at request time |
| --- | --- |
| a `PER_USER` connection with `authorization.enabled=false` | Every resolution of it is refused. There is no verified identity, so anyone claiming `userId=alice` would otherwise resolve Alice's tokens. |
| a `PER_USER` connection while `/v1` is enabled in api-key mode with `eddi.openai-compat.trust-user-headers=true` | Conversations opened through `/v1` carry a caller-supplied user id, so a holder of the shared api key can open a conversation as anyone. Those conversations are refused a `PER_USER` credential — see [Whose identity counts](#whose-identity-counts). |
| a `CALLER_SUPPLIED` connection with `authorization.enabled=false` | Every call through it is refused as `NO_CALLER_CREDENTIAL`: the credential header is read only from an authenticated caller, and with OIDC off every caller is anonymous. |
| an OAuth connection with an inert vault | Every grant it would store or read is refused. Grants are envelope-encrypted with the tenant DEK, and this is the one place the `autoVaultSecret` degrade-to-plaintext pattern is unacceptable — these are refresh tokens. |
| a `MAILBOX` connection with `authorization.enabled=false` | Mailboxes linked before keep working, but no new one can be linked: linking needs an authenticated `eddi-admin`. The write boundary refuses such a connection with a **400**. |
| a `MAILBOX` connection whose `authType` is not `OAUTH2_AUTHORIZATION_CODE` (only reachable past validation) | No mailbox can ever be linked to it. |
| a first-release `OAUTH2_AUTHORIZATION_CODE` connection still bound to `SERVICE` | Validation runs on write only, so the document loads — and fails every call as "not connected", because the flow files its grant under the user who consented and a `SERVICE`-bound resolution looks under a principal nothing can create a grant for. Linking an account to it is refused too: `authorize` answers **400** naming the binding, before the user is sent to the provider's consent screen. Re-save it as `PER_USER`. |

A connection whose `baseUrlAllowlist` sends its credential over plaintext `http://`
to a non-loopback host is reported at **ERROR** while
`allowPlaintextRemoteOrigins` is off (the default), because every
call through it to that origin is refused, and at **WARN** when the effective
`allowPlaintextRemoteOrigins` setting is `true` — see [Plaintext origins](#plaintext-origins).

**Reporting, not refusing, is deliberate**, and the reason is worth stating because
it looks like a weakened control and is not. Refusing meant that an administrator
saving one connection through the REST API — a live, permitted, single request —
left every replica in the cluster unable to boot from that moment on, including
the ones that had not restarted yet and so gave no warning. The next rolling
restart took the deployment down over a config document, fixable only by editing
the database.

Enforcement lives in the two places where it costs nothing and lands on someone
who can act:

* **The write boundary.** `POST /connectionstore/connections`,
  `PUT /connectionstore/connections/{id}` and the duplicate endpoint
  `POST /connectionstore/connections/{id}` answer **400** for a `PER_USER` or
  `CALLER_SUPPLIED` connection when `authorization.enabled=false`, **400** for
  an OAuth connection when the vault is inert, and **400** for a remote `http://`
  origin while `allowPlaintextRemoteOrigins` is off. The
  administrator who wrote it is still looking at it.
* **Per request.** `ConnectionResolver` refuses, and never falls back to the service
  grant. Sending the wrong authority is how one user reads another's data.

The startup report still matters for a document that reached the store some other
way — an import, a direct database write, a downgrade — and for making the refusals
explicable rather than mysterious.

An empty `credential-endpoint-allowlist` is logged as a **warning** rather than an
error, because `STATIC` and `BASIC` connections are unaffected by it. What it costs
an OAuth connection is below.

### Plaintext origins

Set with `allowPlaintextRemoteOrigins` in the [connection settings](#enabling-connections),
or pin it with the `eddi.connections.allow-plaintext-remote-origins` property.

A `baseUrlAllowlist` entry is where a connection's credential is delivered, so an
`http://` origin on anything but loopback puts that credential on the network
unencrypted. While the effective `allowPlaintextRemoteOrigins` setting is `false`
— the default, whether the value comes from the stored connection settings or the
pinning property — such an origin is refused in three places:

| Where | What happens |
| --- | --- |
| Save (`POST`/`PUT`, duplicate, archive import) | **400** naming the property; an import skips the connection with that reason |
| Each request (`ConnectionResolver`) | `TARGET_NOT_ALLOWED` naming the property, before any secret is resolved |
| Boot (`ConnectionStartupGuard`) | Reported at **ERROR** for every stored connection that has one |

Set it to `true` to accept a plaintext internal service deliberately; the origin is
then resolved as before and reported at **WARN** at save time and at boot.
`http://localhost`, `http://127.0.0.1` and `http://[::1]` are allowed either way —
they never leave the machine.

> **Upgrade note.** Earlier builds accepted a remote `http://` origin with a warning.
> After upgrading, **existing connections with a remote `http://` origin stop
> resolving** — every call to that origin is refused as `TARGET_NOT_ALLOWED`, and
> re-saving the connection answers 400 — until the origin is changed to `https://`
> or `allowPlaintextRemoteOrigins` is turned on. The first boot
> names each affected connection at ERROR.

### Two allowlists, and why they are separate

`baseUrlAllowlist` (per connection) says where the **access token** may go.
`credentialEndpointAllowlist` (per deployment, in the [connection settings](#enabling-connections)) says where the
**client secret** may go — the token and authorization endpoints, and only those.
(RFC 9728 resource-metadata discovery is **not implemented**: `McpAuthChallengeParser`
can read a `WWW-Authenticate` challenge, but nothing fetches the metadata document
or selects an authorization server from it.)

They are separate because a client secret mints new access tokens, and because a
connection document must not be able to vouch for its own token endpoint: an
author who can edit one could otherwise point `tokenUrl` at a host they control
and receive the vault-resolved secret on the first refresh. Their origins also
routinely differ (`auth.atlassian.com` versus `api.atlassian.com`).

**A credential endpoint must be https.** `tokenUrl` and `authorizationUrl` are
refused at save time unless they use `https`, or plain `http` to a loopback host
(`localhost`, `127.0.0.1`, `[::1]`) where nothing crosses the network. The token
client applies the same rule again immediately before a request leaves the process,
answering `INVALID_CONFIGURATION` naming `oauth.tokenUrl` with nothing sent: the
allowlist below accepts `http://` origins, and a document that reached the store by
a direct database write never ran save-time validation, so the allowlist alone
would let a client secret travel in the clear.

An empty credential-endpoint allowlist means **no OAuth connection can resolve**.
That is fail-closed on purpose: an unconfigured allowlist is far more likely than
an operator who meant "anywhere".

**A listed origin may be on a private network.** The token request still goes
through `OutboundHttp`, but the SSRF address check — which refuses loopback,
RFC 1918, link-local and cloud-metadata addresses — is not applied to the token
endpoint. The allowlist is a stricter rule than that check: an exact origin an
operator wrote down, not "anything public", and the operator who listed
`https://idp.corp.internal` is exactly the person entitled to point a client
secret at it. Scheme and host are still validated, redirects are still never
followed, and nothing else in EDDI gets the exemption — an httpcall to the same
host is still subject to `eddi.security.ssrf-protection`.

---

## Per-user accounts

```
POST /connections/{name}/authorize?returnTo=/manage/connections   → {"authorizationUrl": "…"}
GET  /connections/callback?code=…&state=…                          (the provider redirects here)
GET  /connections/mine                                             → your linked accounts
DELETE /connections/{name}/grant                                   → unlink
```

`authorize` is `@Authenticated` rather than role-gated: linking your own account
is not an administrative act. The principal comes from the verified identity —
never from a parameter — so there is no way to start a flow on somebody else's
behalf. It is also checked in code and not only by the annotation, because
`@Authenticated` is a no-op when `authorization.enabled=false`; an anonymous
caller gets **403**, naming the reason.

What the four routes answer:

| Situation | Status |
| --- | --- |
| connections disabled (`enabled` off) on `authorize`, `mine` or `disconnect` | **404**, with a body naming the setting to turn on |
| connections disabled on the callback | **404**, empty — there is no caller to advise, only a browser the provider redirected |
| `authorize` while `publicBaseUrl` is unset or not a bare https origin | **400**, naming the setting — the redirect URI cannot be built |
| `authorize` or `disconnect` or `mine` without a verified identity | **403** |
| `authorize` for a connection that does not exist | **404** |
| `authorize` for a connection that is not `OAUTH2_AUTHORIZATION_CODE` | **400** — nothing else is linked by a user |
| `authorize` for an `OAUTH2_AUTHORIZATION_CODE` connection not bound `PER_USER` (one stored before the rule existed) | **400**, naming the binding — the callback could never file the grant |
| `authorize` whose `authorizationUrl` or `tokenUrl` is not on the credential-endpoint allowlist | **400**, naming the origin and the setting |
| `authorize` succeeding | **200** with `{"authorizationUrl": …}` and a `Set-Cookie` binding the flow to this browser |
| the callback, in every outcome including failure | **303** back to `returnTo`, carrying `?connected=<name>` or `?error=<code>` |
| `disconnect` | **204**, whether or not a grant existed — whether a given user linked a given connection is not something to learn by probing |

The 404 for a disabled feature is the same answer the callback gives in that state:
one disabled feature that answers two different ways is a puzzle for whoever is
turning it on. It is also the status whose body actually arrives, since the error
mapper copies a message into the response only for 4xx — a 503 here delivered an
empty body and left the one sentence naming the setting in the server log.

### Who may build agents that use them

A linked account is the user's own: their mail, their files, their tickets. The
connection's `baseUrlAllowlist` says where the token may be sent. It does not say
where the *answer* goes next — the agent's author decides that, with the next
call in the workflow — and the person chatting is never asked.

So a `PER_USER` connection, and a `CALLER_SUPPLIED` one, is used **only from an
agent version and a workflow version that were saved by an author role**
(`eddi.caller-identity.author-roles`, default `eddi-admin`). This is the rule
`${caller:token}` is released under, for the same reason, and it uses the same
mark on each stored version. Among the agent's other workflows, one that no
author saved counts as soon as a configuration it runs names any connection,
because a language-model step finds its tools across all of the agent's
workflows. A `${vars:…}` reference that stands for a connection counts too, also
through another variable. The variable is read at each call, so a change applies at
once. A variable the call's own credential came from counts for that call whatever
it holds by then. Other variables, such as a base URL or a model name, are no
reason to refuse; the server log names the workflow and the variable that is.
The credential of an MCP server or an A2A peer is bound when the turn starts, so
a changed variable reaches it with the next turn, not in a later call of the same
one. When a configuration cannot be read at the moment, the call is refused with
a request to try again; nothing is remembered and no approval is needed. A turn that runs with the caller's credentials withheld — a member turn
of a group nobody vouched for, an agent called by such an agent — uses no linked
account either. That is decided where the turn is started, also when nobody is
signed in at that moment (a self-continuation, an approval somebody else decided,
a group discussion somebody else resumed), and it stays with the work: the resume
of such a turn after an approval, a rerun of it (whoever asks), the continuations
and check-backs it schedules, its replay from the dead letters, and a group
discussion it starts or continues run without linked accounts too, even if the calling agent has been approved
since. A turn the person starts afterwards is judged on its own. `SERVICE`
connections are not affected, and nothing is checked with
`authorization.enabled=false`.

**Your own account in your own agent needs no approval.** A `PER_USER` call still
goes through when the person whose account it uses is the person who saved this
agent version and every one of its workflow versions that no author saved, and
the conversation's user id is authenticated as theirs. Nobody else's
configuration is then involved in where that account's data goes, so an editor
can build an agent and try it with their own linked account. Each agent and
workflow version records who saved it (`savedBy`, set by the store, whatever the
body says). The value is a keyed one-way token of the user id (the deployment's
erasure token), never the id itself, so stored versions and exports name nobody
and an erasure has nothing to rewrite; without the deployment's salt nobody is
recorded. A version saved by somebody else, by nobody signed in, or before the
field existed does not count. Nor does a version the cascade wrote when somebody
else changed a configuration further down: a cascade only moves version numbers,
so it keeps the writer when that is the caller and records none otherwise. The
writer then saves the agent again to go on trying it. Anybody else chatting with the same agent is
refused until it is approved. This does not apply to `CALLER_SUPPLIED`
credentials, which belong to whoever sent the request.

What each person sees:

| Who | When | What |
| --- | --- | --- |
| Whoever saves an API-call, MCP-call or language-model configuration that names such a connection, without an author role | on saving | the save goes through; the answer carries `X-Eddi-Warnings: PERSONAL_ACCOUNTS_NEED_APPROVAL` and a `warnings` sentence, which the Manager shows above the editor. Never a refusal |
| The agent's author | before deploying: `GET /administration/{environment}/deploy/{agentId}/preflight` | a notice `PERSONAL_ACCOUNTS_NEED_APPROVAL` naming the connections and the approval call. Not blocking. In the Manager a dialog opens where the deployment is started: whoever holds an author role sees what an approval vouches for and can approve and deploy the approved version; anyone else gets a request to copy for an administrator. Both may deploy the version as it is, and the same version is not asked about again |
| The agent's author | on deploying | the deploy goes through; the answer carries `X-Eddi-Warnings: PERSONAL_ACCOUNTS_NEED_APPROVAL` and the same sentence in `warnings` |
| An administrator | at startup, after an upgrade | a `[PERSONAL-ACCOUNT]` warning that lists every agent concerned with its connections |
| The person chatting | when a call would have used their account | the call is refused like any other refused connection (`NOT_PERMITTED`), with one plain sentence: the connection was not used because the assistant has not been approved to act with people's own accounts, and an administrator can approve it. No setting or role name is in it |

**Approving an agent** is one call for an author role:

```
GET  /agentstore/agents/{agentId}/personal-accounts?version=3            → what it would vouch for
POST /agentstore/agents/{agentId}/personal-accounts/approval?version=3   → {"approvedVersion": 4, …}
```

The first names the personal-account connections and the agent and workflow
versions no author saved, and says in `mayApprove` whether the caller holds an
author role; the Manager's dialog offers the approval by that answer. The second
vouches for them: each of those workflows is
saved again, unchanged, as a new version, and the agent as a new version that uses
them — exactly what an administrator re-saving them by hand does. Nothing is
marked in place and nothing is deployed; deploy the approved version afterwards.
Check first what the agent runs: every call, and where each one sends its data.

**The approval also releases `${caller:token}`.** The mark an approval sets is
the one that lets an agent forward the sign-in token of whoever chats with it. An
agent whose configuration contains `${caller:token}` is therefore reported with
`alsoForwardsSignInToken: true` — by the `GET`, in the approval's answer and in
the Manager's dialog — together with a sentence saying so, so that whoever
approves sees everything they vouch for. Check where each of those calls sends
the token.

The approval reads and checks every workflow before it writes anything, so a
refusal (`409`, or `503` when a workflow cannot be read) leaves nothing changed.
If a write fails afterwards, the answer says so with `approved: false` and lists
the workflows that were already saved again in `workflowsSavedAgain`; the agent
itself is then not saved and not approved. An error answer with `approved: true`
means the opposite: `approvedVersion` is stored, and the sentence names what is
left. With `deployable: false` that version cannot be used yet: repeat the call for
`approvedVersion`, which finishes it. Repeating the call is always safe: a workflow
that an earlier attempt saved again is taken as it is, not saved a second time.
The approval is for that version only. A later change by someone without an author
role needs a new approval; an agent that did not change is never asked again. The
call answers **409** when the version is not the agent's current one, or when the
agent pins a workflow at an older version than that workflow's current one and
the two differ.

**After upgrading.** No connection document changes. Agents whose current version
or workflows were last saved by an editor stop using linked accounts until an
administrator approves them; the startup warning lists them. Versions saved before
author marks existed are refused too, unless
`eddi.caller-identity.grandfather-pre-upgrade-versions=true` accepts them. That accepts
every such version unseen, also one an editor saved; if you set it to bridge the
approvals, remove it once they are made.

**What remains.** An approval vouches for the documents as they were saved. An
approved agent whose other call takes its target from a `${vars:…}` value or a
prompt snippet still follows a later change to that value by anyone who may edit
it. The same holds for an MCP server's or A2A peer's `apiKey` in an approved
document: only an administrator may store a variable that holds a connection, but
the variable the key names may be pointed at such a variable by its editors. The
connection's `baseUrlAllowlist` applies as always. The rule for one's own account trusts the person to
have looked at what they save: someone who saves a copy of another person's agent
and chats with it uses their own account in it.

**Outside a conversation** nothing changed for people: a personal account was
never used there. MCP and A2A discovery (also the Manager's tool discovery, which
refuses a `${connection:…}` altogether) is sent without a per-user credential, as
before; a document source reads its owner's files through its own path, which
this rule does not touch; scheduled turns and test conversations run as
conversations and are judged like any other.

### When a refusal escapes to a REST caller

A connection refusal reaching a REST boundary is answered with the status that
describes it, message included:

| Refusal | Status |
| --- | --- |
| `INVALID_CONFIGURATION`, `TARGET_NOT_ALLOWED`, `UNSUPPORTED_PLACEMENT`, `NO_CALLER_CREDENTIAL` | **400** |
| `NOT_FOUND` — no connection of that name in this tenant | **404** |
| `NOT_CONNECTED`, `NO_VERIFIED_PRINCIPAL`, `GRANT_UNUSABLE` | **409** |
| `SECRET_NOT_GRANTED`, `NOT_PERMITTED` — the agent may not use the vault secret behind the connection, or has not been approved to act with people's own accounts | **403** |
| `TOKEN_ENDPOINT_UNAVAILABLE` | **503** |

The three "you have not linked an account" reasons are **409** rather than 401 or
403 on purpose: the caller is authenticated and permitted, the resource simply is
not in a state that can serve the request yet, and the action that fixes it is
connecting or reconnecting rather than presenting a different token.

Copying the message through is safe here in a way it is not for a store failure —
these messages are written for the agent designer or end user who has to act on
them and never quote a credential. Without that, every escaping refusal was a bare
**500** with an empty body, and the sentence saying exactly what to fix ("add this
origin to the credential endpoint allowlist", "connect your account
first") reached the server log only. The person who has to act on it is the one
who never saw it.

### Whose identity counts

A `PER_USER` credential is released only to a conversation whose user id something
actually **authenticated**. A user id on its own does not say who asserted it, and
`authorization.enabled=true` is not proof that anybody did: the OpenAI-compatible
`/v1` adapter, in api-key mode with `eddi.openai-compat.trust-user-headers=true`
(the shipped default), believes a caller-supplied `X-OpenWebUI-User-Id` verbatim
once the shared key matches. A holder of that one key can open a conversation as
any user, and anything trusting the conversation's user id would hand them that
user's live SaaS tokens.

So a conversation records **how** its user id came to be, once, at creation:

| Provenance | Means |
| --- | --- |
| `VERIFIED` | The id matched the principal of the authenticated request that created the conversation. |
| `SELF_ASSERTED` | Nobody authenticated it — the caller asserted it, a trusted-proxy header supplied it, it was generated for an anonymous session, it came from an inbound mail (`email:` and `email-anon:` identities of an [email integration](email-integration.md#identity), even with an aligned DKIM pass), or the conversation predates provenance being recorded. |

`PER_USER` resolution requires `VERIFIED`. Anything else is refused, by name, with
the advice that applies: enable OIDC, make the connection `SERVICE`-bound, or opt
in below. A conversation spawned from inside a running turn — a sub-agent, a
delegate, a group member — inherits its parent's provenance, but **only for the
same user id**: inheriting a verification that was never about this subject is how
one user's grant becomes reachable from another's conversation.

**The opt-in.** Authenticating users at a front proxy is a legitimate deployment
rather than a mistake, so `allowUnverifiedPrincipal: true` on a connection accepts
a `SELF_ASSERTED` principal for that connection. What it costs, plainly: with it
on, anyone who can assert a user id to the fronting proxy resolves *that user's*
stored credentials, and nothing downstream re-checks the assertion — the id is the
entire authority for choosing whose refresh token to spend, so a proxy that lets a
caller pick the id it forwards hands out other people's live tokens.
It is default off and per connection rather than per deployment, so turning it on
is a decision about one provider's tokens — proxy identity can be good enough for a
calendar connection while the finance one still demands a principal EDDI verified
itself. It is refused at write time on any binding but `PER_USER`: a flag promising
to loosen an identity check, sitting where it does nothing, reads to the next person
as a posture already in force.

> **Migration.** Conversations that existed before provenance was recorded carry
> none, which counts as **not verified**. A user in a long-running conversation will
> be refused a `PER_USER` credential until that conversation is **started again**
> once. That polarity is the point rather than an oversight: the conversations this
> field exists to distrust are exactly the ones that predate it, and grandfathering
> them would leave the hole open on precisely the deployments that just closed it.
> Nothing else needs migrating — no grant is invalidated, no re-link is required.

The **callback must be a permit path**. The provider redirects the user's browser
to it as a top-level GET with no bearer token, and
`quarkus.oidc.application-type=service` answers an unauthenticated request with a
401 rather than a login redirect. Its guard is the `state`:

* single-use, and **claimed by one conditional write that is the first thing the
  handler does** — validating and then marking consumed is a read-then-write, and
  two concurrent callbacks would both observe it unconsumed and both redeem the
  code;
* server-stored, not in memory, because behind a load balancer the redirect
  routinely lands on a different replica than the one that issued it;
* short-lived (10 minutes) and bound to tenant, connection id and principal, so the
  callback never trusts a request parameter for identity. The id, not only the
  name: if the connection is deleted and another is created under the same name
  while the user is on the consent screen, the callback redeems nothing, and a
  replacement that lands after the grant is stored has that grant discarded.

The state is **not sufficient on its own**, and the reason is the attack people
usually have backwards. The state binds a principal — but on a hostile flow the
*attacker* chooses that principal. They start a link under their own EDDI
account, keep the state, and send the victim the provider's consent link built
around it. The victim consents with their own Google account, the callback files
the resulting tokens under the principal in the row — the attacker — and the
attacker reads the victim's mail on their next turn. Every field in the row is
exactly what it should be.

So `authorize` also issues a **nonce cookie** (`eddi_oauth_nonce_<state>`,
`HttpOnly`, `SameSite=Lax`, `Secure` whenever the public base URL is `https`,
scoped to `/connections`), and the callback refuses unless the request carries
the matching nonce for its state. Only the SHA-256 of the nonce is stored, so
database read access is not enough to complete a flow.

> **If your UI is on a different origin than EDDI**, the call to `authorize` must
> send and store credentials (`fetch(..., { credentials: 'include' })`, and CORS
> configured to allow them) or the browser will never hold the cookie and every
> link attempt will fail at the callback. EDDI-Manager is served from EDDI itself,
> so the default deployment needs no special handling.

**PKCE is mandatory**, not configurable. A public redirect endpoint without it is
an authorization-code interception vector, and no provider in scope lacks S256.

Unknown, expired and already-used states are answered **identically**, and so is
a missing or mismatched nonce cookie. Telling them apart is a state-guessing
oracle, and none of them is actionable by the user beyond "start again".

`DELETE /connections/{name}/grant` deletes **by name**, without requiring the
connection to still exist. The case that matters most is exactly the one where it
does not: an administrator deletes a connection while automatic grant cleanup is
failing, and the user would otherwise be left holding a live refresh token with
no way to revoke it. Unlinking must never be harder than linking was.

---

## Dedicated mailboxes (`MAILBOX`)

A Google Workspace **dedicated mailbox** (`eddi@eddi.solutions`) can only be read over IMAP
with an authorization-code grant: somebody signs in to Google as that mailbox once. That
somebody is an `eddi-admin` acting for the mailbox — not a person linking their own account —
so it is its own binding rather than `PER_USER`. The setup is in
[email-integration.md → Google Workspace](email-integration.md#google-workspace-a-dedicated-mailbox-linked-once-by-an-administrator).

```
POST /connections/{name}/mailbox-grants/authorize?returnTo=…  {"address": "eddi@eddi.solutions"}   → {"authorizationUrl": "…"}
GET  /connections/callback?code=…&state=…                                                     (the same callback)
GET  /connections/{name}/mailbox-grants                                                       → address, status, timestamps
POST /connections/{name}/mailbox-grants/unlink                {"address": "eddi@eddi.solutions"}   → 204
```

All three are `eddi-admin` only, checked in code as well as by annotation. **There is one
flow, not two**: the authorize route writes the same state row, PKCE verifier and nonce
cookie a per-user link does, plus the mailbox address and a hash of the administrator's own
`email` claim, and the one callback branches on the row. The row's principal stays the
administrator — so erasing them withdraws a pending link like any other — while the grant is
filed under **`mailbox:<normalised address>`**, a reserved principal no signed-in user, token
claim or email identity can carry.

Before anything is stored the callback checks two things, and refuses with a redirect error
code otherwise (nothing stored, the state consumed):

| Check | Refusal |
| --- | --- |
| **The account is the mailbox.** `oauth.accountCheck: google-gmail-profile` reads `GET https://gmail.googleapis.com/gmail/v1/users/me/profile` with the new token, through `OutboundHttp` with no redirect; its `emailAddress` must equal the address. The endpoint is a constant, never a document field, and the connection's `baseUrlAllowlist` must name `https://gmail.googleapis.com` — checked at save and again before the token is sent. | `mailbox_account_mismatch`, or `mailbox_account_unverified` when the profile could not be read |
| **The mailbox is not the administrator's own** (their token's `email` claim). Checked at `authorize` too, answering **400** there. A token without an `email` claim skips this check; the account check still binds the grant to the requested address. | `mailbox_is_own` |

The successful link writes an audit-ledger entry `connection.mailbox.link` (connection,
address, administrator); an unlink writes `connection.mailbox.unlink`. The browser returns to
`returnTo` with `?mailboxLinked=<connection>`.

**What a mailbox grant can do.** Only the email channel's IMAP and SMTP login can spend it,
through `ConnectionResolver.resolveMailboxAccessToken`, which takes the integration's own
address and reads the grant filed under it. Every other entry point — `resolve` (httpcall
headers, MCP, A2A, ingestion), `resolveForDiscovery`, `resolveAccessToken` (the system mailer)
and `resolveBasicLogin` — refuses a `MAILBOX` connection with `UNSUPPORTED_PLACEMENT` before
any token is fetched. A grant that reads and sends a whole mailbox is not a tool credential.

**Linking is admin-only; using a linked mailbox is not.** Whoever may save an email
integration (`eddi-admin` or `eddi-editor`) can point one at a `MAILBOX` connection and a
linked address, and its agent then reads and answers that mailbox — exactly as an editor can
already attach an integration to a `SERVICE` connection's shared mailbox. The grant fences off
*how* the credential is spent (only the mail login of an integration naming that address), not
*who* may configure such an integration. Restrict integration authoring where that matters.

**Refresh re-checks the account.** Every refresh that mints a new access token runs the
account check before the token is used. Until the check passes, the new tokens are stored
unbound and with an expiry at the Unix epoch, so no replica serves them, a replica of an
earlier version included, whatever its clock says. A mismatch deletes the grant, logs
`[SECURITY]`, counts `eddi.connection.token.refresh.count{outcome="account_mismatch"}`, and the
poll fails `NOT_CONNECTED`. The delete is fenced by the refresh's claim as well as by the
version and the access token it stored: if the check stalled past the claim's lease and
another replica claimed the grant meanwhile, or the mailbox was linked again, nothing is
deleted, the token is withheld (`503`, still logged `[SECURITY]` and counted), and the claimant
that holds the grant checks the account itself. A profile that cannot be read is not proof of
anything: the grant and a rotated refresh token are kept, but the new access token stays
stored expired, so it is never served unverified and the next request refreshes and checks
again.

**When the grant goes bad.** A missing grant and one Google rejected (`invalid_grant`, so the
grant reads `REFRESH_FAILED`) both reach the mail poll as `NOT_CONNECTED`: the poll waits one
poll interval (never an escalated backoff, so a re-link is picked up by the next poll), the integration's owners are told once a day (`mailbox_not_linked`), and the Manager marks the
mailbox for re-linking. Re-linking replaces the grant.

**What it is not.** Not a person's mailbox, and not domain-wide delegation. Deleting an email
integration does not unlink its mailbox — the grant belongs to the mailbox. A GDPR erasure of
the address as a sender leaves the grant alone, and an erasure of the principal
`mailbox:<address>` is refused as a reserved principal: unlinking is a deliberate
administrator action. Only `google-gmail-profile` exists as an account check today; the field
is an enumeration so other providers can be added.

---

## Refresh, and what happens when it fails

Two conversations hitting an expired grant at once both call the token endpoint.
With rotating refresh tokens — Google, Atlassian — the second call invalidates
the first and a user who did nothing wrong is silently logged out.

The fix is a claim taken **before** the network call:

1. **Claim** — one atomic conditional update on the grant row. Cross-replica gate.
   It also advances the row's version, which therefore doubles as the claim
   generation: the claimant reads the row after claiming, and every later write
   of its refresh is guarded by the version it read.
2. The claimant refreshes; non-claimants poll for its result rather than
   refreshing blind. Immediately before it sends the refresh token, the claimant
   **renews its lease**, in one conditional write that lands only while the claim
   is still its own at the version it read. Reading the grant, opening the refresh
   token and resolving the client credential from the vault all happen after the
   claim and can stall; a claimant whose lease was taken over meanwhile sends
   nothing (`503`, the grant unchanged), because its successor presents the same
   refresh token, and a rotating provider would reject one of the two or revoke
   the grant. A renewal that lands leaves a fresh lease, longer than the longest
   token-endpoint timeout, and the request goes out at once, so the provider has
   it long before anybody else could claim. What this cannot rule out is a
   claimant that stalls for a whole lease between the renewal and the request
   leaving the machine, or a provider that handles a request only after the lease
   ran out.
3. **Keep** the provider's answer at once — the new refresh token, unbound — guarded
   by a version CAS, holding the claim and renewing its lease. A provider that
   rotates refresh tokens has retired the stored one by the time it answers, so the
   checks that still follow (the client credential's fingerprint, a mailbox's
   account) run with the live token already stored: a claimant that stalls or dies
   there leaves its successor that token rather than a dead one.
4. **Bind and release** — a second write binds the grant to the confirmed
   credential and clears the lease. It lands only while the claim is still this
   claimant's with its lease unexpired (by the database's clock), the version is the
   one the keep left, and the stored access token is still the one kept; a DEK
   re-seal in between does not advance the version, and the bind must not write the
   pre-re-seal ciphertext back. A bind that misses writes nothing: the kept pair
   stays unbound and is renewed on its next use.

Every write and the release are **fenced by the claim's own id** (each claim gets a
fresh one, so two claims of the same replica are told apart too) **and by the version
read after the claim**. Once a successor has claimed, a former claimant writes
nothing: not its answer, not a binding, not a `REFRESH_FAILED` mark, and its release
leaves the successor's claim alone. The successor read the row at its own claim's
version, so its keep cannot lose to a late write of the claimant it replaced. A keep
whose lease merely ran out with nobody claiming still lands, and renews the lease.

One case is left to the provider. A claimant that stalls for a whole lease **between
the provider's answer and its keep** loses that answer to the successor that claimed
meanwhile. If the provider rotates refresh tokens, it has already retired the one the
successor presents, so the successor's refresh is rejected and the grant is marked
`REFRESH_FAILED`: the user reconnects. Letting the stalled answer land instead would
make the successor's own answer the one that is dropped whenever the provider
answered both, so one writer per claim is the rule.

The ordering is the design. A version CAS alone is checked at *write* time, by
which point both replicas have already called the endpoint and the provider has
already rotated one token away — the CAS then dutifully serialises two writes,
one carrying a token that is already dead.

**The lease runs on one clock: the database's.** The claimant passes a lease
*duration*, and the store both writes the expiry as database-now plus that
duration and compares it with database-now — `CURRENT_TIMESTAMP` on PostgreSQL,
`$$NOW` on MongoDB (which needs MongoDB 4.2 or later; EDDI supports 6.0+). An
expiry stamped by the claimant's clock and judged by another replica's would free a
live lease early by exactly the skew between them, and a lease freed early is a
second refresh while the first is still in flight. A waiter that gives up polling
does consult its own clock, but only to decide when to *ask* again: the retry is the
same conditional update, and it fails if the lease is still live.

Failure semantics distinguish two cases that a naive implementation conflates:

| Provider says | EDDI does |
| --- | --- |
| `invalid_grant` / `invalid_client` / `unauthorized_client` | Marks the grant `REFRESH_FAILED`. The user must reconnect. A service account has no user: the error names its client id and its secret or key, and the next use tries again. |
| Timeout, 5xx, rate limit, connection refused | **Nothing.** The grant stays usable and the next request retries. |

Conflating them logs every user of a connection out during a five-minute provider
outage, and they come back to "reconnect required" for something that fixed
itself.

There is deliberately **no proactive refresh sweeper**. Lazy refresh with
single-flight is correct and simpler; add one only if telemetry shows cold-start
latency matters.

### A stored token belongs to the credential that obtained it

A stored OAuth token is shared by every agent that uses the connection, and an agent
asking for it is checked against the vault grant of the client secret (or private
key) the connection names **now**. That check alone would not say which credential
**minted** the token: after the secret was rotated, a `${vars:…}` client secret was
repointed to another secret, or the secret's agent grant was changed, a token
obtained under the old state could still be handed out until it expired. So every
grant records a **credential binding**: a fingerprint (a SHA-256, never the secret
itself) of the vault secret the client credential expanded to, that secret's revision
checksum and its agent grant, taken when the tokens were obtained. Over a keyed
checksum (`h1:`) the fingerprint cannot be tested against a guessed secret without
the vault's checksum key. A **legacy** checksum is an unkeyed SHA-256 of the value,
so a fingerprint derived from one supports offline guessing of a low-entropy secret
by whoever can read the grant row, as the legacy checksum itself does, until the
checksum is upgraded to the keyed form (on the secret's next read or a DEK rotation
sweep). A token is handed out only while the connection's credential
still has that fingerprint. Otherwise it is renewed first, through the same claim as
an expiry:

| Grant | When the credential changed |
| --- | --- |
| Service account (`OAUTH2_CLIENT_CREDENTIALS`, `OAUTH2_JWT_BEARER`) | A new token is minted with the current credential and bound to it. |
| Per-user or mailbox (`OAUTH2_AUTHORIZATION_CODE`) | The stored refresh token is presented **with the current client credential**, and the result is bound to it. The grant is never deleted for a changed credential: the user's consent is carried over by the refresh. A provider that refuses it (`invalid_client`, `invalid_grant` — say the secret now belongs to another client) marks the grant `REFRESH_FAILED`, and the user authorizes again. A grant without a refresh token cannot be carried over and needs the same. |

The fingerprint is taken in the same resolution as the credential sent to the
provider: the value is read from the vault, not from this node's plaintext cache,
in one read of the secret's stored record, and the fingerprint is computed from that
record's checksum and grant. Two reads of the stored state on either side of the
value would not do: a value replaced and then restored within the read leaves both
equal while the value read in between is the other one, and a token minted with it
would be stored under the restored state's fingerprint. It is read again after the token request. If the
credential changed while the request was in flight, the token is not handed out
(`503`, `SECRET_CHANGING`; retry): a service token is discarded, and a refreshed
grant stays unbound (its new tokens were stored, unbound, as soon as the provider
answered; see [Refresh](#refresh-and-what-happens-when-it-fails)), so the refresh
token a provider may have rotated is not lost and the next use renews it again. The
one exception is a refresh whose claim was taken over before it could store the
answer (it stalled for a whole lease): it stored nothing, the grant is the
successor's, and if that successor's refresh was rejected because the provider had
rotated the token for the stalled one, the next request finds the grant
`REFRESH_FAILED` and the user reconnects. A
refreshed grant whose fingerprint cannot be read after the provider answered (the
vault briefly unavailable) stays unbound the same way and the request fails with
`503`. A request that joins a token acquisition already under way on its node takes
that token only when it is bound to the credential the connection names now, in
every grant-enforcement mode; otherwise it acquires one under the current credential.
An authorization-code callback whose
credential changed during the exchange, or could not be read after it, completes the
link and stores the grant unbound, provided the provider issued a refresh token: an
unbound grant is renewed on its first use, and without a refresh token it could not
be, so the link is refused instead (`error=exchange_failed`) and the user links again.
A refreshed mailbox grant whose account could not be verified is stored unbound as
well as expired (at the Unix epoch), so no replica serves it before it is checked again,
whatever its clock says and whatever its version.

The secret's `allowedHosts` is checked on the same record, before its value is
decrypted: nothing is decrypted for a token endpoint the list refuses, and the list
checked is the one stored with the value sent (the revision checksum does not cover
the list). A record that cannot be read is a vault outage (`503`, retried), not a
refusal. The agent grant is not part of this read: the credential is resolved for
the token endpoint, outside agent grants, because one token serves every agent of
the connection. The asking agent's grant is checked separately by the connection
resolver, before the token is acquired and again, against the token's fingerprint,
before it is released (below).

The check made after the token is obtained compares the token's fingerprint with the
fingerprint of the credential whose grant it has just checked, expanded once for
both. A grant check alone reads the credential the connection names at that moment:
a `${vars:…}` client secret repointed to a secret the agent is not granted while the
token was minted, and pointed back before the check, would pass it with a token
minted from the other secret. A token whose fingerprint differs is withheld and
obtained once more (the token service renews a token whose credential is no longer
the current one); a credential that keeps changing fails with `503`
(`SECRET_CHANGING`). The token is released only on one snapshot of the secret's
state, this node's cached one or else one read fresh from the vault, whose
fingerprint is the token's **and** whose grant admits the agent: a grant check and a
separate fingerprint lookup could disagree, a grant narrowed between them passing
the check on the wider grant and matching the narrower state's token. A snapshot
with the token's fingerprint that leaves the agent out refuses it (`403`,
`SECRET_NOT_GRANTED`). This applies
under `eddi.vault.grant-enforcement=enforce`, for an access the grant governs.
With grants `off` the binding still decides whether a stored token is served: it
names the credential that minted the token, so a token of a rotated or replaced
client secret is renewed in every mode, and a renewal of a credential that no longer
names a vault secret is refused.

The binding is stored tied to the access token it was written with (the fingerprint
followed by that token's seal IV). A node that replaces the tokens without writing a
binding, such as a node of an earlier version during a rolling upgrade or a
rollback, leaves the binding of the previous tokens on the row; the tie no longer
matches, so the row reads as unbound and is renewed once, rather than as bound to a
credential its new tokens were perhaps not obtained with. A DEK rotation sweep
re-ties the binding to the re-sealed token.

The comparison reads the secret's state as this node has cached it, the same state
the agent's grant check just read, and confirms a difference against the vault
before renewing anything. A rotation, a variable write or a grant edit therefore
takes effect the way every grant change does: on the node that made it at once, on
the others when the secret-changed event reaches them (or when their cache entry
expires). No token is deleted eagerly; a token bound to an old state is simply never
handed out again. The token request itself does not use that cache for the value:
on a node that has not yet seen another node's rotation, a cached value could be the
old one while the vault already reports the new revision, and the token minted with
it would be stored as the new revision's.

**Upgrading.** A grant stored before this release has no binding (MongoDB: no
`credentialBinding` field; PostgreSQL: `credential_binding` is `NULL`). On PostgreSQL
the column is added to an existing `connection_grants` table on the store's first use
(`ALTER TABLE … ADD COLUMN IF NOT EXISTS`), **when the database role EDDI runs as may
run DDL**. A role without DDL rights is served only while the table already has every
column the store needs, so the schema owner adds this one **before** a replica of this
release serves traffic:

```sql
ALTER TABLE connection_grants ADD COLUMN IF NOT EXISTS credential_binding VARCHAR(128);
ALTER TABLE connection_grants ADD COLUMN IF NOT EXISTS org_id TEXT NOT NULL DEFAULT 'default';
```

The second column records the organization a grant belongs to, always `default` in this
release. `connection_name_claims` needs it as well, and four more columns (see
[Export and import](#export-and-import)).

Until then every grant read and write of the new replicas fails (`Failed to create the
connection_grants schema`), and every connection call with them. Replicas of the
previous release name their columns explicitly and are unaffected by the added column,
so it can be added while they still serve traffic. MongoDB needs nothing.

Each grant stored before this release is renewed **once**, on its next use: a service
account mints a new token, a per-user grant refreshes. Nothing has to be re-linked,
except:

- **An authorization-code grant that holds no refresh token.** Its access token cannot
  be served (nothing says which client credential obtained it), cannot be bound to the
  current credential for the same reason, and cannot be renewed under it. On its
  **first use after the upgrade**, even while its access token is still valid, it is
  marked `REFRESH_FAILED` and the user (or, for a mailbox, the administrator) links the
  account again. Find these grants before the upgrade, so their users can re-link right
  after it and the workflows that depend on them do not stop unannounced:

  ```sql
  -- PostgreSQL
  SELECT tenant_id, connection_name, principal, expires_at FROM connection_grants
   WHERE encrypted_refresh_token IS NULL AND status = 'ACTIVE';
  ```

  ```javascript
  // MongoDB
  db.connection_grants.find({ encryptedRefreshToken: null, status: "ACTIVE" },
                            { tenantId: 1, connectionName: 1, principal: 1, expiresAt: 1 })
  ```

  Keep the rows whose connection is `OAUTH2_AUTHORIZATION_CODE`; a service account
  (`OAUTH2_CLIENT_CREDENTIALS`, `OAUTH2_JWT_BEARER`) has no refresh token by design and
  simply mints again. The same happens after the upgrade to a grant without a refresh
  token whose client credential changes.
- **A grant whose renewal the provider rejects.** If the connection now uses another
  client credential than the one the grant was obtained with, the provider can refuse
  the refresh (`invalid_client`, `invalid_grant`), the grant is marked `REFRESH_FAILED`,
  and the user authorizes again.

A DEK rotation sweep that upgrades a secret's
legacy checksum changes its fingerprint the same way, and costs the same one renewal.
A binding written by an earlier build of this release, before it was tied to its
access token, reads as unbound and costs the same one renewal.

---

## Rotating the key that holds them

Grants are sealed with the tenant's DEK, so `POST /secretstore/secrets/{tenantId}/rotate-dek`
touches every linked account in the tenant. It is safe to run with users connected,
and the reason is that **rotation adds a key rather than replacing one**.

A tenant holds one DEK row per **generation**, and every sealed value records the
generation that sealed it. Rotation:

1. **Verifies** — opens every existing generation with the current master key, so a
   wrong `EDDI_VAULT_MASTER_KEY` is discovered before anything is written.
2. **Commits** — *inserts* the next generation. One statement, guarded by a unique
   key on `(tenant, generation)`, and the single atomic point in the whole
   operation. From here new values seal with the new key while every existing row
   still names a generation that exists and decrypts.
3. **Sweeps** — moves rows onto the new generation one at a time, each write guarded
   on the state the row was read in, so a refresh landing mid-sweep is never
   overwritten with a re-seal of the tokens it replaced. Handing back a refresh
   token the provider has already rotated away is how a sweep would log a user out.

**Old generations are never deleted.** That is what makes an interrupted sweep
harmless rather than fatal: a row the sweep did not reach still names a key that
opens it. Deleting the generation a row still names is the failure this design
exists to remove, so nothing in EDDI does it — pruning one is an operator decision
that requires knowing no row still names it.

A partial sweep is **reported, not hidden**. The REST call answers **500** with a
message saying that the new generation is active, that at least *N* sealed rows
still name an older one, and that the operation is safe to **re-run** — a re-run
picks up exactly the rows the previous one left, provided they can be opened (see
below for one that cannot). Each grant
gets two attempts against a concurrent writer; a row losing twice is a row being
refreshed continuously, and leaving it costs nothing. A grant whose tokens cannot be
opened at all is **skipped, not fatal**: it is logged by connection name, counted in
`eddi_vault_reseal_failures_total{participant="connection-grants"}`, included in
the *N*, and every other grant still moves — one corrupt row used to end the sweep
for the whole tenant. Such a grant is already unusable and stays in the *N* on every
re-run; its user has to reconnect the account (`DELETE /connections/{name}/grant`,
then link it again), which replaces the row.

Each token is **bound to its row**: sealed with AES-GCM associated data naming the
connection, the principal and the field (access or refresh), so a token copied into
another user's grant does not open there. Both tokens of a grant are sealed in one
call under one generation — the row records a single `dekId`. Grants sealed before
this still open, and are re-sealed bound when they are next refreshed or swept; see
[secrets-vault.md → Envelope Encryption](secrets-vault.md#envelope-encryption).

The ordering is what this design is for. Re-sealing everything and then swapping
the key is the obvious shape and the dangerous one: any interruption between the
two steps leaves rows that neither key opens, so a routine, documented,
compliance-driven rotation silently disconnects every linked account in the tenant
and is discovered one `invalid_grant` at a time, days later, with no way back.
Refusing to rotate at all while grants exist is the other candidate and is worse
again — it makes a compliance control unusable from the moment the first user links
an account.

Grants join the sweep through the `SealedDataRotationParticipant` SPI, discovered
by CDI so that `ai.labs.eddi.secrets` stays a leaf package — anything else that
seals data joins by implementing it, and the vault does not learn about it.
[KEK rotation](secrets-vault.md#key-rotation) re-wraps **every** generation, not
just the newest, and leaves ciphertext untouched.

---

## Export and import

An agent archive carries the connections its configurations reference. Exporting an
agent scans every archived config for `${connection:name}` — an httpcall header, an
mcpcalls or A2A `apiKey`, wherever an author put one — and writes each referenced
connection's document into `connections/{connectionId}.connection.json`. A connection
nothing references is not exported, and neither is a reference to a tenant other than
the default.

**What travels is the document, and only the document**: name, `authType`, `binding`,
`staticAuth` or `oauth` block, `baseUrlAllowlist`. Every secret-bearing field in it is a
`${vault:…}` reference, so the target needs the same vault entries — exactly as it does
for any other exported config — and nothing resolved ever enters the archive. **Grants
are never exported.** Linked accounts stay where they were linked; a user links again on
the target.

On import, a connection is created only when the target holds **no connection of that
name**. An existing one is **never overwritten** — it is a live credential configuration,
possibly with linked accounts filed under that name — whatever the import strategy. The
create runs through the same gate as `POST /connectionstore/connections`: the `eddi-admin`
role (an `eddi-editor` may run an import, but connections it would create are skipped;
one that already exists is relied on like any skip, below, and while another request's
create of the name is still in flight the editor's import fails with **409**), structural
validation, the deployment checks (`PER_USER` and `CALLER_SUPPLIED` need OIDC, OAuth needs
an active vault, a remote `http://` origin needs `allowPlaintextRemoteOrigins`)
and the name claim. A document the deployment refuses is
**skipped with the reason logged**, not a failed import — the agent is still worth having,
and the refusal names what to fix. Skips of both kinds are counted in an
`X-Connections-Skipped` header on the import response.

A connection the import **did** create is part of the import's rollback, on every
strategy including `upgrade`: if a later resource or the upgrade fails, it is removed
again. So is a create the import cannot account for — a create answer carrying no
resource URI, or a descriptor that cannot be written (without one the name never
resolves) — which fails the import rather than leaving a connection behind it.

**A rollback never removes a connection another import relies on.** Two imports of
archives carrying the same connection can overlap: the first creates `jira`, the
second finds the name taken, skips its own create and writes configs referencing
`${connection:jira}` — and then the first fails and rolls back. Deleting `jira` there
would leave the second agent with a credential reference that resolves to nothing, and
a scan for references at rollback time cannot see configs the second import has not
written yet. The [name claim](#security-rules) arbitrates instead, with two marks that
exclude each other, each a single conditional write on the claim's row:

* An import that **skips** a connection marks its claim as **relied on** before it goes
  on, under a token of its own. The reliance is provisional: once the import has landed
  (a `207` upgrade included — part of it landed) it becomes permanent; if the import
  rolls back instead, its rollback takes the reliance back — but only once nothing of it
  references the connection any more: after it restored what it updated and deleted the
  configs it created. If one of those steps fails, a config of the import may still
  reference the connection, so the reliance stays and the connection is kept, with a
  `WARN` per connection; once nothing references it, delete it by hand if it is not
  wanted. An import that crashes in between leaves it provisional — its configs may have
  been written — so the connection is kept. No reliance ever affects an explicit delete.
* A rollback **withdraws** a connection it created before deleting it, which succeeds
  only while nobody relies on it. Then the document and its descriptor are deleted and
  the claim released. A relied-on connection is **kept**, and the rollback says so at
  `WARN` — but the claim records that its creator gave it up: if every import relying
  on it rolls back too, the last one to take its reliance back withdraws and deletes it
  in the creator's place (and keeps it, with a `WARN`, if that delete fails). One that
  landed keeps it for good. A connection whose claim is missing or names another
  connection, or whose claim store cannot be written, is kept too. A delete that fails
  after the withdrawal takes it back, and keeps the descriptor: the descriptor is deleted
  only after the document, so a connection that could not be deleted still resolves by
  name.
* An import that finds the connection it would rely on **being withdrawn** fails with
  **409**, writes nothing of its own and rolls back what it created — retrying creates
  the connection from the archive. An import whose create is refused with 409 because
  another request created the name a moment earlier relies on that connection like any
  skip — once the name lookup resolves it: a claim alone is not a finished create, since
  the creator records the connection on its claim before it writes the descriptor, and a
  descriptor write that fails removes the connection again. While the create is still in
  flight, the import asks again a few times and then fails with 409 for the caller to
  retry; it never skips without the mark. A name lookup or claim store that fails fails
  the import too. The same holds for a connection
  whose document exists but whose claim does not name it yet (its create has not
  finished recording it): the import waits briefly and decides again, and fails with 409
  if it is still unrecorded. If the claim store cannot record a reliance, the import fails
  rather than skip unprotected.
* A connection that predates name claims has no claim to mark and is skipped as
  before. No rollback removes it: a rollback only removes connections it created, and
  those always have a claim.

What this does not cover: a hand-written config, or one saved through the API, that
references a connection an import created while that import is still running —
nothing marks those, so a rollback can still remove the connection under them. And
during a rolling upgrade, a node of an earlier release neither marks the connections
its imports skip nor withdraws before it deletes, so imports on those nodes behave as
before. A takeover of a claim, by any release, leaves no mark behind to the next
holder: each mark names the connection it applies to, and counts only while the claim
holds that connection. A reliance that a rolling-back import cannot take back (the claim
store is unreachable) stays, and keeps the connection; so does that of an import that
crashed. A **withdrawal** whose rollback crashed before it finished stays too, and what
it leaves depends on how far it got:

* **The connection is still live** (the rollback stopped before deleting it): every later
  import that references the name fails with 409, and retrying does not help, since
  nothing finishes the withdrawal on its own. Check that nothing references
  `${connection:<name>}` (or that the configurations that do are the failed import's
  leftovers), then delete the connection explicitly
  (`DELETE /connectionstore/connections/{id}` with its current `version`), which releases
  its claim; the next import creates it from its archive.
* **The connection is already gone** (the rollback deleted it but stopped before
  releasing the claim): an explicit delete has nothing left to delete and cannot release
  the claim. Nothing is needed: the claim names a connection that no longer exists, so
  the next create of the name — an administrator's, or a rerun of the import — takes it
  over. On PostgreSQL the marks are four columns (`relied_on_connection_id`,
`withdrawing_connection_id`, `reliants` — the provisional reliances, `TEXT[]` — and
`abandoned_connection_id`) the store adds to `connection_name_claims` on its first
start; a database role without DDL rights needs them added by hand, together with the
`org_id` column every insert names. Run this as the table's owner before the first replica
of the new release starts:

```sql
ALTER TABLE connection_name_claims ADD COLUMN IF NOT EXISTS relied_on_connection_id VARCHAR(64);
ALTER TABLE connection_name_claims ADD COLUMN IF NOT EXISTS withdrawing_connection_id VARCHAR(64);
ALTER TABLE connection_name_claims ADD COLUMN IF NOT EXISTS reliants TEXT[];
ALTER TABLE connection_name_claims ADD COLUMN IF NOT EXISTS abandoned_connection_id VARCHAR(64);
ALTER TABLE connection_name_claims ADD COLUMN IF NOT EXISTS org_id TEXT NOT NULL DEFAULT 'default';
```

## Security rules

### Who may do what

| Endpoint | Roles |
| --- | --- |
| `GET /connectionstore/connections/descriptors` — list connections | `eddi-admin`, `eddi-editor` |
| `GET /connectionstore/connections/{id}` — read one document | `eddi-admin` (as stored), `eddi-editor` (legacy literals redacted — see below) |
| `POST`, `PUT`, `DELETE` and the duplicate `POST /{id}` | `eddi-admin` only |
| `GET /connectionstore/connections/jsonSchema` | `eddi-admin` only |
| `POST /connections/{name}/authorize`, `GET /connections/mine`, `DELETE /connections/{name}/grant` | any authenticated user — see [Per-user accounts](#per-user-accounts) |
| `GET /agentstore/agents/{id}/personal-accounts` — which personal-account connections an agent version names, and whether it may use them | `eddi-admin`, `eddi-editor` with edit access to the agent |
| `POST /agentstore/agents/{id}/personal-accounts/approval` — approve an agent version to act with people's own accounts | an author role (`eddi.caller-identity.author-roles`, default `eddi-admin`) — see [Who may build agents that use them](#who-may-build-agents-that-use-them) |
| Deploying an agent that names a connection | use access to each connection, with workspaces enforced — see [Naming a connection is using it](#naming-a-connection-is-using-it) |
| `POST /connections/{name}/mailbox-grants/authorize`, `POST …/mailbox-grants/unlink`, `GET /connections/{name}/mailbox-grants` | `eddi-admin` only — see [Dedicated mailboxes](#dedicated-mailboxes-mailbox) |

Writes are admin-only because a connection is an egress channel plus a
credential — the same class of capability as a vault write. The two reads admit
an editor because an httpcall author cannot write `${connection:jira}` without
knowing that `jira` exists, and the Manager's picker needs the same list. Reading
is safe: a document carries only `${vault:…}` references, `clientId` is public by
definition, and every secret-bearing field is refused a literal at write time.

A document saved **before** those rules existed can still hold a literal, so a
caller who is not `eddi-admin` reads a copy. In it `oauth.clientSecret`,
`oauth.privateKey`, `staticAuth.passwordRef`, `staticAuth.valueTemplate` and each
`oauth.extraAuthParams` entry keep their value only if it passes the rule save-time
validation applies to that field — reference-only for the first three, the template
rule, the key-and-value rule — and otherwise read
`<redacted: a literal value where a vault reference is required - an eddi-admin must re-save this connection>`.
Everything else, including `name`, `authType`, `binding` and
`staticAuth.headerName`, is returned unchanged. An `eddi-admin` reads the document
as stored, so a legacy literal can be found and replaced. With
`authorization.enabled=false` role checks are off entirely and every caller is
treated as an administrator, exactly as `@RolesAllowed` is.

* **Only a reference is ever inherited, never a token.** Configs carry
  `${connection:name}`; the credential exists in memory for one outbound request.
* **Tokens are envelope-encrypted** with the vault's per-tenant DEK — the same
  key hierarchy as every other secret, so there is one key to rotate and one
  master key to protect rather than two. **DEK rotation carries them across**, and
  the shape of that is what makes a routine compliance rotation safe to run with
  users linked — see [Rotating the key that holds them](#rotating-the-key-that-holds-them).
* **Grants are never exported**, never returned by any REST endpoint, and never
  logged. `/connections/mine` returns connection name, status, scopes and expiry,
  enumerated explicitly rather than serialised from the entity.
* **A name is unique per tenant, case-sensitive.** `${connection:jira}` names
  one connection and must keep naming the same one. The connection document store
  cannot carry a unique index on a field inside the document, so uniqueness is
  enforced by a durable **name claim**: one row per `(tenant, name)` in
  `connection_name_claims` — a MongoDB collection under a unique index, or a
  PostgreSQL table under a unique constraint. A create claims the name before it
  writes anything; exactly one create on any replica wins, and every other is
  answered **409**. The claim records which connection holds the name, and a
  delete, soft or permanent, gives it back. A claim left by a create that crashed
  before recording its connection is taken over after two minutes by the
  database's clock, and one naming a connection that no longer exists is taken
  over at once — both by a compare-and-set, so two creates cannot both take it. A
  connection created before claims existed is found by a name scan on the next
  create of its name, which is answered **409** and backfills its claim. If the
  descriptor a name lookup reads cannot be written, the create fails and the
  document is removed again, rather than leaving a connection nobody can resolve.
* **Deleting a connection deletes its grants**, decided by re-reading the
  connection's `(tenant, name)` at its *current* version rather than by the
  `permanent` flag or the version in the request — a soft delete already stops the
  name resolving, and leaving live refresh tokens at rest for a connection nobody
  can use is not a revocation.
* **A connection cannot be renamed.** The name is both what `${connection:…}`
  refers to and what every grant is filed under, so a rename would orphan this
  connection's grants and hand them to whatever is created under the old name
  next — a fresh connection, possibly to a different provider, resolving other
  people's live refresh tokens on its first call. Create a new connection and let
  users link it.
* **A connection's `authType` and `binding` cannot change while it has linked
  accounts.** The rename rule protects the name a grant is filed under; this
  protects what the grant *is*. Re-saving a `PER_USER` authorization-code
  connection as `STATIC` or as `SERVICE`-bound client credentials would leave
  every user's refresh token at rest under a name the resolver never reads them
  for, and off a linked-accounts page the connection no longer has. `PUT` answers
  **409** naming the number of linked accounts and the two ways forward: each user
  unlinks with `DELETE /connections/{name}/grant`, or the administrator deletes the
  connection — which cascades to its grants — and creates the new one. The count
  and the update are not atomic, so an account link already in flight could land
  between them; both sides re-check after their own write. The update counts again
  once it is written and deletes any grant that appeared (logged at WARN with the
  number), and the OAuth callback re-reads the connection once its grant is stored
  and deletes that grant — redirecting with `exchange_failed` — if the connection is
  gone or no longer a `PER_USER` authorization-code connection. Whichever write
  lands first, one of the two re-checks sees it.
* **A private key never leaves the process, and never reaches a log.** It is resolved
  from the vault per token request, used to sign, and dropped. Only the signed
  assertion is sent, and only to an allowlisted token endpoint. Every refusal about a
  key — not PKCS#8, PKCS#1, encrypted, under 2048 bits, a malformed key file — is a
  fixed sentence with no cause attached, because a JSON parser's exception quotes the
  text it choked on, and that text is the key. A key file is parsed when it is used,
  not when the connection is saved: saving checks only that `privateKey` is a vault
  reference, and resolving a secret just to inspect it would be a use of it.
* **`VaultGrantChecker` follows the hop.** A `${connection:name}` is an *indirect*
  vault reference: the connection document holds the `${vault:…}` client secret.
  Without following it an agent could use a credential it was never granted
  simply by naming somebody else's connection.
* **`PER_USER` fails closed twice** — at the write boundary (creating one on a
  deployment without OIDC is a 400) and per request (the resolver refuses without a
  *verified* principal, not merely a present one — see
  [Whose identity counts](#whose-identity-counts)). It never falls back to the
  service grant: sending the wrong authority is how one user reads another's data.
  The startup guard *logs* rather than throwing, deliberately: a fatal check there
  meant one permitted REST write left every replica unable to boot, and the next
  rolling restart took the deployment down over a config document.
* **A `PER_USER` credential belongs to the conversation's owner**, not to whoever
  is driving the current request. The two are the same person on an ordinary turn
  and are *not* on a **HITL resume**: the resume request is made by the approver —
  often an administrator, by design — while the call being approved belongs to the
  user who asked for it. Both the user id and its provenance are therefore read
  from the **stored conversation**, never from the resuming request. That
  distinction exists because a resume proves who approved and says nothing about
  whose credentials the approved call may spend; reading the request identity there
  ran approved calls against the approver's SaaS account, and the approval did not
  mean what the approver was shown.
* **The token client goes through `OutboundHttp`, and follows no redirect.**
  It sends with `RedirectPolicy.NEVER` deliberately. Ordinary redirect following
  preserves method and body on a 307/308, and checks the target only against the SSRF rules, never against the
  credential-endpoint allowlist. A token request carries the client secret in an
  `Authorization` header or the form body, and always a refresh token or a code
  plus verifier in the body, so a followed redirect would hand all of that to
  whatever host an allowlisted endpoint pointed at. Any 3xx from a token endpoint
  is therefore answered as `TOKEN_ENDPOINT_UNAVAILABLE` — the grant is untouched
  — with a message saying a token endpoint must not redirect.

---

## Metrics

Exposed at `/q/metrics`. **Tags are bounded categoricals only** — a connection
name is author-supplied and unbounded, so tagging with it would let a config
author mint Micrometer series without limit and publish provider names to anyone
who can read the endpoint.

| Metric | Tags | `outcome` values |
| --- | --- | --- |
| `eddi.connection.resolve.count` | `authType`, `binding`, `purpose` (`call`, or `ingestion` for a run reading its owner's account), `outcome` | `success`, plus the lower-cased refusal reason: `not_found`, `invalid_configuration`, `no_verified_principal`, `not_connected`, `no_caller_credential`, `grant_unusable`, `target_not_allowed`, `token_endpoint_unavailable`, `unsupported_placement` |
| `eddi.connection.resolve.time` | `authType`, `binding` | — |
| `eddi.connection.grant.missing.count` | `binding` | — (incremented alongside a `not_connected` resolve: the per-user "not connected yet" signal) |
| `eddi.connection.oauth.authorize.count` | `outcome`, `authType` | `issued` |
| `eddi.connection.oauth.callback.count` | `outcome`, `authType` | `success`, `bad_state`, `binding_mismatch`, `provider_error`, `exchange_failed`, and for mailbox links `account_mismatch`, `account_unverified`, `own_mailbox` |
| `eddi.connection.token.refresh.count` | `outcome` | `success`, `minted`, `invalid_grant`, `transient`, `credential_changed` (the client credential changed while a token was obtained with it), `account_mismatch` (a refreshed mailbox grant of another account: deleted, or its token withheld when the refresh no longer held the grant) |
| `eddi.connection.token.refresh.claim.count` | `outcome` | `claimed`, `awaited`, `lease_released`, `lease_expired` |

All seven carry the `eddi.` prefix (scraped as `eddi_connection_…_total`), which is
what lets `MetricsDashboardCoverageTest` see them: the four OAuth and refresh
meters used to be registered unprefixed through a helper the guard could not read,
and were absent from the full dashboard and the metrics reference on a green
build.

Three of those are worth knowing by name:

* **`binding_mismatch`** on the callback means a state that was otherwise valid
  arrived **without the nonce cookie** that started the flow. That is either a link
  followed in a different browser or the confused-deputy attack described above, so
  it is counted separately even though the browser is told nothing that
  distinguishes it from `bad_state`.
* **`lease_released`** means a refresh claimant handed the lease back without
  writing a token — it failed transiently, or it died — so a waiter stopped polling
  and claimed instead. A rising count is a provider having a bad time, not a bug.
* **`eddi.connection.resolve.count`** is emitted with `authType=unknown` and
  `binding=unknown` when the *name* did not resolve, because at that point there is
  no connection to read either from. A deleted or misspelled connection therefore
  shows up rather than failing every turn behind a flat dashboard.

---

## Limitations

* **Language models, embedding models and vector stores do not accept
  `${connection:…}`** and refuse it with an explanatory error. A connection
  resolves to an HTTP *header*, while those builders need a bare credential, and
  there is no honest way to derive one — stripping a scheme prefix off a static
  template is a guess, and a guess that is wrong for one provider out of many
  produces an authentication failure with no visible cause. Those caches are also
  keyed on *unresolved* parameters by design. Use `${vault:…}`, which does
  everything a `SERVICE`-bound connection would there.
* **Slack channel integrations** still use their own `botToken` field. Channel
  types added from 6.7.0 on (the coming Teams and Discord adapters) are
  *connection-backed* instead: `platformConfig.connection` names a `SERVICE`-bound
  connection, any key the type does not declare is refused at save time, and
  the credential is resolved on every send against the real destination. The
  email channel already worked this way.
* **Personal knowledge bases** — the one place a `PER_USER` grant is used without
  the person present: a source that reads its owner's own OneDrive. See
  [`rag.md`](rag.md#a-persons-own-onedrive-drive-me). Nothing from such a
  knowledge base is retrieved in a group conversation.
* **Group conversations and `PER_USER`** — whose token a group member should spend
  is an open question, and nothing in the group path answers it. A member
  conversation is opened under the group conversation's own `userId`, so it takes
  whatever provenance that moment can establish: `VERIFIED` when the member
  conversation is created on an authenticated caller's own thread or inherited from
  a parent turn for the same user, `SELF_ASSERTED` — and therefore refused — on an
  asynchronous or scheduled discussion, where nobody is present to verify anything.
  That is an accident of when the discussion starts rather than a decision about
  whose authority a debating agent carries. Decide before relying on it. What is
  settled: once somebody other than the starter takes part, neither `PER_USER` nor
  `CALLER_SUPPLIED` is used
  ([details](group-conversations.md#discussions-other-people-take-part-in)).
* **No dynamic client registration** (RFC 7591). An admin registers the client
  once and stores the id and secret.
* **Live sync does not carry connections.** Agent ZIP export and import do (see
  [Export and import](#export-and-import)); the instance-to-instance sync in
  [Agent Sync](agent-sync-guide.md) transfers workflows, extensions and snippets
  only, so a synced agent whose header reads `${connection:jira}` needs `jira`
  created on the target by hand or by a ZIP import.
* **Revocation is local.** Deleting a grant stops EDDI resolving it; EDDI does
  not call the provider's revocation endpoint, so the token stays live at the
  provider until it expires.

---

## See also

- [Secrets Vault](secrets-vault.md) — where every credential actually lives
- [httpcalls](httpcalls.md) — including `${caller:token}`, the same-origin special case
- `mcpcalls` configurations — connecting to somebody else's MCP server, whose `apiKey` accepts a connection reference
- [HITL](hitl.md) — approving a connection-backed call before it runs
- [Google Workspace](google-workspace.md) — a worked `PER_USER` recipe: Gmail and Drive as LLM tools on each user's own account
- [OneDrive tools](onedrive-tools.md) — the same pattern against Microsoft Graph: read-only file search on each user's own OneDrive
