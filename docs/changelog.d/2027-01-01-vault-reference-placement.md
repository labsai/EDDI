## 🔒 fix(secrets): an httpcall sends a host-restricted vault secret only as its credential, unless the secret allows more (2027-01-01)

**Repo:** EDDI (`fix/vault-reference-placement`)

### What was wrong

- **H2 of the 2027-01-01 security review.** `allowedHosts` keeps a secret from other hosts, not from the author of a call.
  An editor could put `${vault:…}` into the body of an httpcall to the *allowed* host and have that host return it
  re-spelled (an LLM API does that on request; the proof used a host that reversed it). The stored response is scrubbed of
  the exact value and its usual encodings, which a transformed value does not match, so the editor read the secret.
- **L14.** A vault, variable, connection or context name with a dot in it did not survive templating: Qute read everything
  after the first dot as a property, and the request went out with a literal `$` (`Authorization: Bearer $`). The setup
  wizard's own key names contain dots. That bug hid H2 for those keys, so the two are fixed together.

### What changed

- New permission `sendAsData` on a secret, set by an administrator with `PUT …/grant` or when the secret is created. Absent
  means no. Without it a secret restricted by `allowedHosts` is resolved only where it is unmistakably the credential
  (`CredentialPlacement`): the whole value of a header with a credential name, alone or after one scheme word, a parameter
  of an `Authorization` scheme, or the whole value of a query parameter with a credential name. The body, the URL path,
  other headers and parameters, and a reference inside longer text are refused, after `${vars:…}` expansion and before the vault is asked for the value.
  A tool call that needs approval is refused at the gate, not after somebody approved it.
  The permission is checked on the very record the value is read from, so a secret replaced in between is not sent on another
  value's permission. A retry that is refused does not hide the
  result of the attempt that was sent.
- A secret whose new value could not be stored after `sendAsData` was taken away answers with `sendAsDataWithdrawn: true`.
- The entries of a model's `customHeaders` and `customQueryParams` are judged the same way, at save and when the model is
  built. An OpenRouter key in `X-Title` would be shown as the app's name, in a task as in an httpcall.
- `setup-api` refuses an `apiAuthHeader` that is no credential header before it vaults `apiAuth`.
- Saving, patching, duplicating or importing an httpcalls configuration that is certain to do this is a `400`
  naming the call, the field, the secret and the call that allows it (`ApiCallVaultPlacementGuard`). What depends on a
  variable or a template branch is left to run time, so a save never refuses what may be sent.
- `eddi.vault.data-placement` = `enforce` (default) | `warn` | `off`; any other value stops the start. At startup one
  `[SECURITY]` warning names the stored configurations concerned, including older versions that deployed agents pin.
- `ReferencePassThroughNamespaceResolver` returns an object that collects the further segments of a dotted name, so every
  namespace that uses it (`vault`, `eddivault`, `vars`, `connection`, `context`, `caller`) hands the reference back as
  written.

### Design decisions

- **The permission is stored as its keyed tag and nothing else.** The two grant lists carry such tags because somebody who
  can write the database could otherwise open them; a plain boolean next to them would have been the weaker neighbour.
- **Headers and query parameters are judged by name.** The server decides what `text` or `X-Title` means, and a token sent
  as the `text` of a chat message reaches its author without any re-spelling. The names are those for which EDDI hides a
  literal, plus a few (`appid`, `*passphrase`, `jwt`, `CF-Access-Client-Id`). A list of content headers was tried first and
  missed `X-OpenRouter-Title` and ntfy's `t` at once. Families whose last part the author makes up (`*-Meta-*`,
  `Upstash-Forward-*`, `Helicone-Property-*`) do not count, and a line break in a header value is refused. A vendor header with an unusual name needs the permission.
- **`Authorization` may hold a scheme with parameters,** at most 64 characters of the configuration's own text. Text in front
  of a secret moves the cut of a host that echoes a shortened value into the secret, so it has to stay short.
- **What is left** is a host that gives a credential header or parameter back as content, or forwards it (GitLab's webhook
  `token`).
- **A secret without `allowedHosts` is not held to the rule.** Whoever may use it can send it to any host in a header, so
  refusing it in a body would protect nothing. This keeps the upgrade breakage to secrets an administrator pinned to
  hosts, and login forms that post what a chat user typed keep working. Pinning a secret later brings it under the
  rule, so the grant response (and its dry run) names the stored httpcalls that are refused from then on.
- **A secret that does not exist yet does not fail a save**, so a configuration can be imported before its secrets are stored.
  Nor does a reference into another tenant: the answer would tell any editor which secrets a space holds.
- **The setup wizard does not reuse an entry with `sendAsData`** when it looks for a key the vault already holds.

### Left open

- The Manager's secret dialogs do not show or edit `sendAsData` yet; they leave it as it is.

**Files:** [`VaultDataPlacement.java`](../../src/main/java/ai/labs/eddi/secrets/VaultDataPlacement.java),
[`ApiCallVaultPlacementGuard.java`](../../src/main/java/ai/labs/eddi/modules/apicalls/impl/ApiCallVaultPlacementGuard.java),
[`ReferencePassThroughNamespaceResolver.java`](../../src/main/java/ai/labs/eddi/modules/templating/impl/ReferencePassThroughNamespaceResolver.java),
[docs](../secrets-vault.md#where-in-an-httpcall-a-secret-may-go-sendasdata)
