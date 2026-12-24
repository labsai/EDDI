## Editors can pick stored API keys (2026-12-23)

**Repo:** EDDI (`feat/editor-key-list`)

An `eddi-editor` could already use a shared vault key by typing `${vault:name}`, but the Manager's key dropdown reads the
admin-only secret store. The store answered 403 and the dropdown disappeared without a word.

**What changed**

- New `GET /secretstore/keys` (`IRestSecretKeys`, `RestSecretKeys`, `SecretKeyView`) for `eddi-admin` and `eddi-editor`: key names
  with a state, `AVAILABLE`, `AGENT_NOT_GRANTED` or `NO_HOST_LIMIT`. No values, grants or hosts.
- `SecretKeyPicker` uses it for anyone who does not manage the vault. A locked key is shown but not inserted, and the picker
  offers a request text to copy for an administrator. If the list cannot be read, the field says so.
- A field says what its key is for (`usage`): channel credentials, signing secrets and knowledge bases follow other rules than an agent's
  keys. The Dream key field now also knows its agent.
- An editor is no longer offered "Create new secret" or "Store in vault", which the server refused.
- The Platform Operator knows where editors find key names (revision note).
- `email-self-test.test.tsx` failed now and then on a busy machine: it moved the clock before the panel had started its poll timer. The
  four tests that move the clock now wait for that timer.
- The permission map has a new `secrets.list` capability, pinned to the endpoint's roles.

- The listing is answered with `Cache-Control: private, no-store`. A refused refresh (403) drops the names the picker had; after
  any other failed refresh it keeps them. A failed listing is also reported beside a field that already holds a reference.

**Decisions**

- A separate resource instead of a widened method on `IRestSecretStore`, so nothing the store returns can reach an editor by accident.
- Editors see the names of locked keys, except when workspaces are enforced: there a name can tell one team what another works on.
- A key without `allowedHosts` counts as locked, because any configuration could send it anywhere. A signing field is the
  exception: its secret is never sent anywhere. This is advice in the picker; what
  a hand-typed reference may do is unchanged.
- Secrets typed into conversations are left out, because their names carry a hash of the user's id. Agents' signing keys are left out
  too, since no reference may resolve them. With workspaces enforced, so are keys that agent setup named after an agent.

**Known limits:** HTTP call configurations have no key picker for anybody, so an editor still types the reference there. A workspace's own
keys are not listed in the picker; it points to the Workspaces page. Keys stored before `allowedHosts` existed show as locked, except in signing fields,
until an administrator limits their hosts.

**Next:** opening the setup wizard to editors, then sending the request to administrators inside EDDI.
