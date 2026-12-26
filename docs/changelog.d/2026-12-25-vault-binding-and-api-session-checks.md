## 🔒 fix(vault, mcp, openai, spaces): grant lists are tagged, unbound sealed data retires itself, MCP sessions belong to their opener, the /v1 key must be a real one (2026-12-25)

**Repo:** EDDI (`fix/vault-binding-and-api-session-checks`)

### What an operator has to do after upgrading

Nothing, in the normal case. Read the startup log once: it says what the vault migrated
and when the two upgrade windows close.

- **Rolling upgrades that take longer than a day:** set `eddi.vault.binding-settle-period`
  to something longer *before* the first node of the new version starts.
- **`/v1` with a shared key and authentication on:** a production start is now refused
  when `eddi.openai-compat.api-key` is `sk-eddi-demo`, `sk-eddi-change-me`, shorter than
  16 characters or of fewer than 6 distinct characters. Replace the key
  (`openssl rand -hex 32`), or start once with `eddi.openai-compat.allow-weak-api-key=true`
  to get there. Without authentication (the demo stack) the start only warns.
- **Once the upgrade has settled** (the log says "Every sealed value is bound to its
  row", and no secret is listed as refused): optionally set
  `eddi.vault.grant-binding=enforce` and `eddi.vault.accept-unbound-legacy-data=false`.
  Both pin the result outside the database.
- **After restoring secrets from another copy, or after a rollback to the previous
  version in which grants were edited:** secrets may be listed as needing review. Confirm
  them on the Secrets page, or all at once with
  `POST /secretstore/secrets/admin/accept-stored-grants`.

### What changed and why

**1. A secret's grant lists carry a keyed tag.** `allowedAgents` and `allowedHosts` are
plain columns that a grant edit rewrites without touching the value, and an empty list
means "no limit". Each list is now stored with an HMAC-SHA256 tag
over the tenant, the key name and the list's meaning, under a key derived from the
vault's KEK-wrapped checksum key (`VaultGrantBinding`). Every write of a list writes its
tag in the same statement, on MongoDB and PostgreSQL (two new nullable columns,
`allowed_agents_tag` and `allowed_hosts_tag`; two new document fields). Before a secret
is resolved, and before its grant is read for a decision (`getMetadata`), both tags are
checked (`VaultGrantGuard`). A list without a valid tag is refused with a message for
the administrator; the listing marks it (`grantUnverified`), the Manager shows it on
the row with a one-click confirm, and the startup log names every such secret.

- *One tag per list*, not one for both: a grant edit and a host edit are independent
  single-column writes, and a combined tag would be broken by two legitimate edits at
  the same time.
- *The meaning is tagged, not the spelling*: every way to write "all agents" gives one
  tag, order and duplicates do not matter, and an absent host list equals an empty one,
  so the two stores verify alike.
- *Not in the tag*: ciphertext and DEK generation. Value, DEK and KEK rotations leave
  tags valid.
- *`getMetadata` checks, `getStoredMetadata` does not.* The host check after a cached
  resolution and the resolver's grant cache both read the grant through `getMetadata`,
  so it has to be checked there too. The administrator's views and edits use the new
  `getStoredMetadata`, because a grant that is not believed must still be visible and
  replaceable.

**2. Upgrade without a migration step.** The first node that starts with the check
writes a signed record of when it did. For `eddi.vault.binding-settle-period` (24 h) a
list without a valid tag is accepted, tagged (a guarded write: the list must still mean
what was read) and logged. That is no weaker than before the upgrade and is what lets
nodes of the previous version keep editing grants in a mixed cluster. A pass at every
start (`VaultBindingMigration`, off the startup thread) tags what nobody reads.

**3. Values sealed without row binding retire themselves.**
`eddi.vault.accept-unbound-legacy-data` used to default to `true` for good, and sealed
runtime data (OAuth grants) was re-sealed only by a DEK rotation. The property is now
unset by default. The same startup pass re-seals named secrets nobody has read and, via
the new `SealedDataRotationParticipant.rebindAll`, OAuth grants on the generation they
are on. A pass that finds nothing left records it, and after the settle period unbound
values are refused. An explicit `true` or `false` wins. Inside the settle period an
unbound value that still appears is accepted and the record withdrawn.

**4. An MCP session answers only the account that opened it** (`McpSessionOwnership`,
a Vert.x filter below authentication). Another account naming the `Mcp-Session-Id`
gets `404`, like an unknown session, for calls, the event stream and termination. The
principal name is compared, so a renewed token keeps the session.
`eddi.mcp.bind-sessions-to-caller=false` turns it off.

**5. `tools/list` shows a caller the tools of their roles** (`McpToolFilter`, from the
existing `McpToolTiers`). Listing only: a call is still judged by name and then by the
tool's own gate, so a hidden tool still answers `FORBIDDEN`. The filter never throws
(the MCP server reads a throwing filter as "yes"). `cacheScope` is `PRIVATE`.
`eddi.mcp.role-aware-tool-list=false` turns it off.

**6. The `/v1` shared key is judged** (`OpenAiApiKeyStrength`), as the vault master key
is: see above.

**7. Sharing by address refuses instead of guessing.** A bare e-mail address that is one
account's principal or sign-in name and another account's *verified* e-mail is refused,
naming both as `user:<principal>`. The explicit `user:` form means exactly that
principal when one exists, so the refusal's own advice works.

### The failure matrix for 1–3, and the test that holds each row

| State | Outcome | Test |
| --- | --- | --- |
| Row written by this version | verifies, inside and after the window | `VaultGrantBindingTest.NewRow` |
| Grant edit, guarded grant edit, host edit, value rotation | still verifies | `NewRow.everyWriteKeepsTheTag` |
| DEK rotation, KEK rotation | tags untouched, still verifies | `NewRow.rotationsKeepTheTags` |
| Row from before the tags, inside the window | resolves, is tagged on read or by the startup pass | `OldRow` |
| Row from before the tags, never touched, after the window | refused, listed, one call repairs | `OldRow.afterTheWindowItNeedsConfirmation` |
| List changed or tag removed after the window | refused | `ChangedOutsideEddi` |
| Tag and list taken from another row | refused | `NewRow.tagsAreBoundToTheRow` |
| Old-version node edits or creates inside the window | accepted and tagged | `MixedCluster` |
| Old-version node edits after the window | refused until confirmed; the edit is kept | `MixedCluster.oldNodeAfterTheWindow` |
| Second new node starts later | shares the first node's window | `MixedCluster.theWindowIsTheDeploymentsNotTheNodes` |
| Record removed, tagged rows exist | no new window, refused | `Record.removedRecordDoesNotReopen` |
| Record and tag key removed | no new window either: the rows still carry tags | `Record.removedRecordAndKeyDoNotReopen` |
| Record removed, tag key damaged | tagged row refused, message names `adopt-master-key` | `Record.removedRecordAndDamagedKeyRefuse` |
| `enforce`, store without metadata | refused | `NoMetadata.enforceRefusesWithoutMetadata` |
| Tagging loses its race to an untagged change | not reported as tagged or accepted, stays refused | `OldRow.lostRaceIsNotReported` |
| Confirming lists that are no longer stored | `CHANGED`, nothing tagged | `OldRow.confirmOnlyWhatWasShown` |
| Record forged | not believed | `Record.forgedRecordIsNotBelieved` |
| Whole store restored from before the upgrade | migrated again, without a restart | `Record.restoredOlderStoreIsMigratedAgain` |
| Record and every tag removed | indistinguishable from "not upgraded"; only `enforce` refuses | `Record.everythingRemovedLooksLikeAFirstUpgrade` |
| Secrets from before the tags restored into an upgraded store | refused; `accept-stored-grants` repairs all | `RestoredCopy.olderSecretsIntoNewerStore` |
| Older list and its own older tag put back | verifies (a tag is not a version) | `RestoredCopy.olderStateOfTheSameRow` |
| Tag key replaced (`adopt-master-key`) | every list tagged anew by that explicit admin action | `ReplacedKey` |
| Store without metadata | nothing recorded, nothing refused | `NoMetadata` |
| Unbound named secret nobody reads; unbound OAuth token | re-sealed by the startup pass | `VaultUnboundRetirementTest.passResealsEverything`, `ConnectionGrantResealerTest` |
| Clean pass, after the settle period | unbound refused | `retiresAfterACleanPass` |
| Unbound value appears inside the settle period | accepted, record withdrawn | `anOlderNodeStillWriting` |
| Something could not be re-sealed | nothing recorded, everything keeps opening | `notCleanMeansNotRetired` |
| Copy restored from before the binding, after retirement | refused; `=true` + restart brings it back | `restoredCopyIsRecoverable` |

**8. What a confirmation covers.** `PUT …/grant` confirms the lists the request carries
and no other; when the other list still awaits confirmation the answer carries
`grantUnverified` and a note. `POST …/grant/accept` takes the lists that were reviewed
and answers `409` with the current ones if they changed. A confirmation or a startup
pass reports a secret only when its tags were really written. The Manager sends the
row's lists with "Confirm as shown" and both lists from the access dialog.

**9. When the tag key is unusable.** Tagged secrets are refused whether or not the
record is present, the listing keeps working and marks them, and the confirm calls
answer `409` naming `adopt-master-key`. A record that is missing while any secret
carries a tag, valid or not, opens no new window. Under `enforce` nothing passes
unverified, a store without vault metadata included.

**10. MCP with lazy authentication.** The session check resolves a deferred identity
instead of reading "nobody", and a request whose credentials nothing resolved owns
no session.

**11. Review follow-ups.** Confirming a grant is one guarded statement over both lists
and both tags on MongoDB and PostgreSQL (`confirmSecretGrantTags`), so one list is never
confirmed without the other. The bulk call returns `unresolved` next to `accepted`.
`PUT …/grant` takes `expectedAllowedHosts` and writes the host list only if it is still
the one that was loaded; the Manager's dialog sends it. The startup pass counts a row it
could not inspect as not confirmed, so an interrupted pass does not start the countdown
for unbound values, and it asks for the window's deadline for every row. The MCP session
check also covers a path-named session when the header is present, and forgets a
session only after the endpoint has ended it. The signed-in e2e stack uses a shared key
the new `/v1` check accepts.

### Design decisions

- **Time, not membership, ends the window.** The cluster knows its live members, but a
  node of the previous version does not advertise a version, and a single node has no
  cluster. A period is simple to state and to change.
- **Fail closed after the window, with one call to repair.** No path makes a secret
  unreadable for good: a refused secret is confirmed with one click or call, and an
  unbound value is brought back with one setting and a restart.
- **What stays possible, and is documented:** an older list put back with its own older
  tag verifies; and somebody who can write the database can remove the record *and*
  every tag, which looks like a deployment that has not been upgraded.
  `eddi.vault.grant-binding=enforce` and `eddi.vault.accept-unbound-legacy-data=false`
  close the second.
- **The shipped realm's `eddi-mcp` client is unchanged.** Its scope mapping is exactly
  the five roles the MCP tool tiers use, and `offline_access` has to be a *Default*
  scope: MCP clients request only the scopes EDDI advertises, so an Optional one is
  never asked for and logins would again end with the 30-minute SSO session.

**Files:** [`VaultGrantBinding.java`](../../src/main/java/ai/labs/eddi/secrets/crypto/VaultGrantBinding.java),
[`VaultGrantGuard.java`](../../src/main/java/ai/labs/eddi/secrets/impl/VaultGrantGuard.java),
[`VaultUnboundRetirement.java`](../../src/main/java/ai/labs/eddi/secrets/impl/VaultUnboundRetirement.java),
[`VaultStateMarker.java`](../../src/main/java/ai/labs/eddi/secrets/impl/VaultStateMarker.java),
[`VaultBindingMigration.java`](../../src/main/java/ai/labs/eddi/secrets/impl/VaultBindingMigration.java),
[`VaultSecretProvider.java`](../../src/main/java/ai/labs/eddi/secrets/impl/VaultSecretProvider.java),
[`MongoSecretPersistence.java`](../../src/main/java/ai/labs/eddi/secrets/persistence/MongoSecretPersistence.java),
[`PostgresSecretPersistence.java`](../../src/main/java/ai/labs/eddi/secrets/persistence/PostgresSecretPersistence.java),
[`RestSecretStore.java`](../../src/main/java/ai/labs/eddi/secrets/rest/RestSecretStore.java),
[`ConnectionGrantResealer.java`](../../src/main/java/ai/labs/eddi/connections/grants/ConnectionGrantResealer.java),
[`McpSessionOwnership.java`](../../src/main/java/ai/labs/eddi/engine/mcp/McpSessionOwnership.java),
[`McpToolFilter.java`](../../src/main/java/ai/labs/eddi/engine/mcp/McpToolFilter.java),
[`OpenAiApiKeyStrength.java`](../../src/main/java/ai/labs/eddi/integrations/openai/OpenAiApiKeyStrength.java),
[`OpenAiStartupGuard.java`](../../src/main/java/ai/labs/eddi/integrations/openai/OpenAiStartupGuard.java),
[`UserDirectory.java`](../../src/main/java/ai/labs/eddi/engine/security/spaces/directory/UserDirectory.java),
[`secrets.tsx`](../../ui/manager/src/pages/secrets.tsx);
docs: [`secrets-vault.md`](../secrets-vault.md), [`mcp-server.md`](../mcp-server.md),
[`open-webui-integration.md`](../open-webui-integration.md),
[`configuration-reference.md`](../configuration-reference.md), [`metrics.md`](../metrics.md).

### Not run locally

The new MongoDB and PostgreSQL statements run against real databases in
`MongoSecretPersistenceTest` and `PostgresSecretPersistenceTest` (Testcontainers).
`McpCallerIdentityIT` drives the listing and the session check through the real MCP
transport with two accounts; like every `*IT` it runs in CI and was not run locally.

```decision-log
| 2026-12-25 | A secret's grant lists are believed only with a keyed tag; rows from before are tagged during a 24 h settle period, after which a list without a valid tag is refused until an administrator confirms it | The ciphertext was bound to its row, the grant lists were not | AAD over the grant (needs the DEK and a re-seal on every grant edit; a mixed cluster would make secrets unreadable); one tag over both lists (broken by two concurrent legitimate edits); flipping `accept-unbound-legacy-data` to false (breaks upgrades) |
```
