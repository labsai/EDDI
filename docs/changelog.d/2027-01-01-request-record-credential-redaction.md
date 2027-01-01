## 🔒 fix(security): request records, patches, variables and exports no longer reveal or redirect a literal credential (2027-01-01)

**Repo:** EDDI (`fix/request-record-credential-redaction`)

### What changed and why

A security review found places where a plaintext credential in a configuration, hidden from everyone
but an administrator on `GET`, came back another way.

- **Request record (H1).** The record of an executed httpcall used narrower rules than the
  configuration read. A query parameter named `key`, a `pwd` body field and any body credential
  shorter than 8 characters were readable by every user who chatted with the agent. The record, the
  approval preview and the log line now apply the read's own rules, and the configured literals join
  the set of values removed from a response that echoes them. Both conversation reads, the GDPR
  export and the template preview also redact records stored before this fix.
- **JSON Patch (M1, L7).** A non-administrator's patch could copy a hidden header into
  `queryParams/key`, or a multi-cookie header into one the read redacts only in part. A hidden
  credential may now change its path only through an array shift.
- **Global variables (L6).** An editor could send a literal credential to another host by changing the
  `${vars:…}` its destination is read from. Such an httpcall, model, embedding model or vector store
  is no longer built while an editor can write the variable (`LiteralCredentialGuard`).
- **Export (L8).** A number or boolean under a credential name in a JSON request body, and a
  credential query value in a `request.path` without a leading `/`, left the export in clear.

### Design decisions

- One rule set: `ConfigSecretRedactor` decides for the record too, and a parity test walks its name
  lists over every view of a record.
- The approval preview hides by name only what the configuration holds as a literal, so an approver
  still sees a `key` or `token` taken from the call's arguments. Fingerprints are unchanged: approvals
  waiting across the upgrade stay valid.
- Words, short numbers and very short literals are hidden in their place but not searched for in
  other text: `?key=customer_id` must not rewrite the data a call fetched.
- The variable rule is checked when the request is built, not when the variable is written: there are
  several writers, the variable can be written first, and every version of every configuration would
  have to be searched. It applies only with `authorization.enabled=true`.

### Upgrade

Configurations that pair a plaintext credential with a `${vars:…}` destination stop working with
authorization on and workspaces off. Literals of the shapes above should be rotated, since stored
conversations still hold them. Both are in
[Upgrading from 6.5](../upgrading-from-6.5.md#changes-after-670).

### Open

The variable rule does not cover model parameters outside LLM tasks and knowledge bases (Dream, group
judge and consolidation, a parser's `semanticFallback`).

**Files:** [`ConfigSecretRedactor.java`](../../src/main/java/ai/labs/eddi/secrets/sanitize/ConfigSecretRedactor.java),
[`LiteralCredentialGuard.java`](../../src/main/java/ai/labs/eddi/secrets/LiteralCredentialGuard.java),
[`ConfigJsonPatcher.java`](../../src/main/java/ai/labs/eddi/configs/patch/ConfigJsonPatcher.java),
[`SecretScrubber.java`](../../src/main/java/ai/labs/eddi/secrets/sanitize/SecretScrubber.java)
