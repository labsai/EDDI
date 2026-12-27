## Vault and MCP sessions: when a check cannot be made (2026-12-27)

**Repo:** EDDI. **Branch:** `fix/vault-grant-check-failures`. Follows the vault binding and API session checks.

### What changed

- Whether a store keeps vault metadata is now a property of the store
  (`ISecretPersistence.keepsMetadata`), no longer concluded from what was read. MongoDB and
  PostgreSQL both keep it, so in `auto` every secret is refused whenever the tag key cannot
  be had: the database does not answer, the key or the master key check does not open, or a
  metadata entry holds no text. The message names which of these it is and what to do. A
  server that has loaded the key keeps checking with it through a database failure.
- A MongoDB document with fields of another type is one marked and refused secret instead of
  a failed listing. PostgreSQL treats a list it cannot parse the same way.
- Whenever a row is handed out without a check (`off`, or a store that keeps no metadata) the
  log says so once with the reason.
- `adopt-master-key` tags what is stored once, returns it, and opens no new acceptance
  window. A server whose key is not the stored one writes neither the record nor tags over
  the new ones.
- A provisional claim on a session of the older MCP transport ends with its request and after
  a minute at the latest, and an accepted message takes over nobody else's session.
- `PUT …/grant` is audited (`vault.grant.update`) with the actor and both lists before and
  after. Cached copies are dropped before an entry is written, so a slow ledger delays no
  revocation; the entry is written also when dropping them fails.
- A grant edit that ends after its host list was written, for whatever reason, drops the clients
  built under the old list. The `409` for a changed agent list tells with `hostsWritten` whether the
  hosts were written, and passes on the warning about a missing ledger entry. The Manager's access
  dialog follows it: a host edit that was not written stays in the dialog and is sent again.
- `adopt-master-key` also completes when the record of the upgrade period is damaged, and writes a
  sound one.
- The Manager's access dialog says when stored destinations could not be read and were left
  out, and saves "no restriction" for such a secret only when that is chosen.
- Storing a value for a space secret whose grant awaits confirmation works and says so in the
  warnings header. Agent setup and `POST …/grant/agents/{agentId}` answer such a secret with
  the reason and the way to confirm it instead of an internal error.
- Inside the upgrade period a tag that cannot be written no longer fails the read that the
  period allows; the row is tagged at a later read or pass.
- `grantsNeedConfirmation` in the answer of `adopt-master-key` follows from the stored secrets,
  so repeating an interrupted adoption still says what is left to confirm.
- Confirming grants needs the key the vault stores now. A server whose key was replaced answers
  `409` and asks for its restart instead of writing tags the other servers refuse.
- An acceptance window opens only when there is no record, no secret carries a tag and the
  server has not read a record before. A record that cannot be read opens none. A window opened
  on a vault that holds secrets is a `[SECURITY]` warning in the log.
- An accepted message on the older MCP transport leaves another account's provisional claim and
  its remaining time as they are.
- Storing an existing secret again with lists is audited as a grant edit, for the vault and for a
  space. Each entry holds the lists its own write replaced and stored, which both stores now return
  from the write. A write whose outcome is unknown is recorded as attempted, with the lists asked for.
- A grant edit or confirmation whose entry the audit ledger does not take stays in effect. The entry
  goes to the log (`[SECURITY]`, as JSON, each list cut by itself when it is very long), `eddi_vault_grant_audit_lost_total` counts it (attempts with an unknown outcome included) and the answer has a
  warning.
- Storing a secret, or its host list, with an unknown outcome drops the cached copies on every server,
  since the write may be stored. A failure to drop them does not replace the original error.
- `adopt-master-key` makes sure a record of the upgrade period exists before it replaces the key, so an
  adoption that is interrupted opens no acceptance window later.
- The Manager's Workspaces page shows the warning that comes with a stored space secret, as the Secrets
  page does.
- Agent setup names the vault's reason and the repair call to administrators only; other callers
  are told to ask an administrator to confirm the key.
- The messages for a damaged salt, master key check and system value name the entry and how to
  repair it, and a damaged marker left over from a finished salt migration is removed at the start.
- The Manager's access dialog asks for "no restriction" to be chosen also when a secret awaiting
  review has no destinations.
- Both stores' guarded writes agree that a list holding `null` is neither an absent nor an
  empty list.

### Design decisions

- **Refuse, say why, and recover without help where possible.** A database that does not answer ends by itself and is
  reported as that. A damaged key or record names the call that repairs it (`adopt-master-key`, `accept-stored-grants`,
  or storing the secret again).
- **A new installation and an upgrade are as before.** Secrets from before the tags are accepted during the upgrade period;
  only a key or record that is there and cannot be used is a reason to refuse.
- **One damaged row never blocks the others.** It is marked in the list and refused alone.

### Upgrade

Finish the upgrade on all servers before adopting a master key: a server of the earlier release opens a new acceptance
window when it adopts one.

Before putting a database back to a copy from before the upgrade, stop every server. A server that keeps running refuses
the untagged secrets until `accept-stored-grants`; earlier it opened a new acceptance window by itself.
