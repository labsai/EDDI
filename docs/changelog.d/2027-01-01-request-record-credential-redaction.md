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
  is no longer built while an editor can write the variable (`LiteralCredentialGuard`). Cascade steps,
  judges, model-backed guardrails, companion-text models and a parser's `semanticFallback` included;
  an approver is not asked about such a call.
- **Export (L8).** A number or boolean under a credential name in a JSON request body, and a
  credential query value in a `request.path` without a leading `/`, left the export in clear.

### Design decisions

- One rule set: `ConfigSecretRedactor` decides for the record too, and a parity test walks its name
  lists over every view of a record.
- The approval preview hides by name only what the configuration holds as a literal, so an approver
  still sees a `key` or `token` taken from the call's arguments. Fingerprints are unchanged: approvals
  waiting across the upgrade stay valid.
- The record hides generously, a response only what is unmistakably the credential: words, short
  numbers, very short literals and text around a template are hidden in their place but not searched
  for, and a configured literal never renames a response's field. `?key=customer:{properties.id}` must
  not rewrite the data a call fetched. [Security](../security.md#editors-never-read-a-plaintext-credential-back)
  has the exact minimum.
- The literals of a JSON body are marked in the configured text, before the template is rendered
  (`ConfiguredBodyMask`). Looking for them in the rendered body was defeated by what a user typed into
  it: a quote, a repeated field. The body is rendered once; the request is sent without the marks, and
  the record, preview and log line have the marked values replaced. Two renders could differ
  (`{uuidUtils:generateUUID()}`).
- The marks are random per process. A call whose data brings one is refused, so a mark that leaked
  could not be used to have a credential put into another field.
- A body that becomes JSON only when it is rendered (`{"n":{properties.n},"password":"…"}`) is now
  read by position in the configuration read, the variable guard and the export as well.
- An argument that is itself a JSON document is redacted decoded, so `"pass\u0077ord"` inside it
  hides nothing from approval cards, traces and audit samples.
- Where the places are not known (a stored record, a body whose configured form is not JSON), a body
  that does not parse or repeats a field is withheld whole when it names a credential field. New
  records carry `configuredLiteralsHidden` to tell them apart.
- The variable rule is checked when the request is built, not when the variable is written: there are
  several writers, the variable can be written first, and every version of every configuration would
  have to be searched. It applies only with `authorization.enabled=true`.

### Upgrade

Configurations that pair a plaintext credential with a `${vars:…}` destination stop working with
authorization on and workspaces off. Literals of the shapes above should be rotated, since stored
conversations still hold them. Both are in
[Upgrading from 6.5](../upgrading-from-6.5.md#changes-after-670).

### Open

- The variable rule does not cover an agent's Dream settings or a group's SERVICE judge and
  consolidation.
- A body that is no JSON before it is rendered, even by position (a loop over objects, an `{#if}`
  around a field): the configuration read and the approval preview can show a short literal in it, and
  the variable rule does not count it. The record hides it by name, or withholds the body.
- The approval preview shows values a call takes from variables, properties and arguments under a
  credential name, except vault values and what the older name rule masks.
- A form-encoded request body (`pwd=admin&password=hunter2`) is only scanned by shape, by the
  configuration read and the record alike, so short values in it stay visible in both. The export
  takes such a body apart.

**Files:** [`ConfigSecretRedactor.java`](../../src/main/java/ai/labs/eddi/secrets/sanitize/ConfigSecretRedactor.java),
[`LiteralCredentialGuard.java`](../../src/main/java/ai/labs/eddi/secrets/LiteralCredentialGuard.java),
[`ConfigJsonPatcher.java`](../../src/main/java/ai/labs/eddi/configs/patch/ConfigJsonPatcher.java),
[`SecretScrubber.java`](../../src/main/java/ai/labs/eddi/secrets/sanitize/SecretScrubber.java)
