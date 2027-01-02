## 🔒 fix(security): VIEW on a configuration no longer carries its plain-text credential (2027-01-02)

**Repo:** EDDI (`fix/view-does-not-carry-literal-credentials`)

### What changed and why

With workspaces enforced, `VIEW` (from `published` or a share) hid a stored plain-text credential from the
reader but let them use it: a duplicate copied it, and a workflow step naming the configuration ran it. An editor of
another space could send their own prompts with the owner's LLM key. Now a stored literal stays with those who may
`EDIT` the configuration:

- **Duplicate:** without `EDIT`, the copy has the credential fields empty and the response carries
  `X-Eddi-Warnings: CREDENTIALS_DROPPED`. Covers LLM, httpcalls, MCP-calls, RAG, channel, group, parser, workflow and
  agent, deep copies included.
- **Reference:** naming such a configuration is a `403` that says what to do. Covers workflow steps, an LLM task's
  summary model and document index, a group's `onApproved` action, agents (judged through their workflows), import and
  sync.
- **Deploy:** the same question, for the person deploying, next to the space and connection checks. The preflight
  reports it too.
- An agent update no longer fails because the caller lost `VIEW` on a workflow the agent already names at that version.
- The docs now say that publishing discloses the configuration.

### Design decisions

- What `published` grants is unchanged: that is a documented decision, and snippets and knowledge bases are shared
  through it.
- "Literal" is what `ConfigSecretRedactor` hides from a reader, so the two rules cannot disagree.
- A reference the stored version already had is carried over, as for `VIEW`; the deploy asks again. A group is never
  deployed, so it keeps only the very version it names: an older one may still hold the key its owner moved into the
  vault. Deployments that are running, and their restart, are not touched.
- A merge import is refused before it replaces a document it could not write back, as for the other authoring rules.
- The warning is also in the response's `warnings`. A duplicated workflow answers with
  `{"resourceUri": …, "warnings": […]}` instead of the bare URI when credentials were left out.

### Left open

- What `ConfigSecretRedactor` does not find is still copied and usable: a short password or a `passphrase` in a body
  with unquoted `{…}`, `password=…` in a form body, XML bodies, a secret in a URL path, a key in a prompt. The plain read
  shows these too. `fix/request-record-credential-redaction` improves templated bodies.
- The Manager does not show the warning after a duplicate yet.
- A summary model or document index named without a version follows a literal its owner stores later, until the next
  deploy.

### Overlap

`fix/restricted-provider-doors` checks `VIEW` and the provider in the same places; both checks stay. On import and sync
its `dropUnusable` runs before this guard, its `restoreLlm` does not call this guard, and `duplicateLlm` uses
`copy.document()` with the provider check inside `LenientConfigWrite`.

**Files:** [`StoredCredentials.java`](../../src/main/java/ai/labs/eddi/configs/rest/StoredCredentials.java),
[`StoredCredentialGuard.java`](../../src/main/java/ai/labs/eddi/engine/security/spaces/StoredCredentialGuard.java),
[`SpaceReferenceGuard.java`](../../src/main/java/ai/labs/eddi/engine/security/spaces/SpaceReferenceGuard.java),
[`workspaces.md`](../workspaces.md)
