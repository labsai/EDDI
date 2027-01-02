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
- A reference the stored version already had is carried over, as for `VIEW`; the deploy asks again. Deployments that
  are running, and their restart, are not touched.

**Files:** [`StoredCredentials.java`](../../src/main/java/ai/labs/eddi/configs/rest/StoredCredentials.java),
[`StoredCredentialGuard.java`](../../src/main/java/ai/labs/eddi/engine/security/spaces/StoredCredentialGuard.java),
[`SpaceReferenceGuard.java`](../../src/main/java/ai/labs/eddi/engine/security/spaces/SpaceReferenceGuard.java),
[`workspaces.md`](../workspaces.md)
