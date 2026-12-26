## 🔒 fix(vault, mcp, openai, spaces): grant lists are tagged, unbound sealed data retires itself, MCP sessions belong to their opener, the /v1 key must be a real one (2026-12-25)

**Repo:** EDDI (`fix/vault-and-session-binding`)

### What an operator has to do after upgrading

Nothing, in the normal case. Read the startup log once: it says what the vault migrated
and when the last pass of the two upgrade windows is due.

- **Rolling upgrades that take longer than a day:** set `eddi.vault.binding-settle-period`
  to something longer *before* the first node of the new version starts.
- **`/v1` with a shared key and authentication on:** a production start is now refused
  when `eddi.openai-compat.api-key` is `sk-eddi-demo`, `sk-eddi-change-me`, shorter than
  16 characters or of fewer than 6 distinct characters. Replace the key
  (`openssl rand -hex 32`), or start once with `eddi.openai-compat.allow-weak-api-key=true`
  to get there. Without authentication (the demo stack) the start only warns.
- **`eddi.vault.grant-binding` with a misspelled value** no longer starts; it is `auto`,
  `enforce` or `off`.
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
start (`VaultBindingMigration`, off the startup thread) tags what nobody reads. The end
of the period refuses nothing by itself; see 12.

**3. Values sealed without row binding retire themselves.**
`eddi.vault.accept-unbound-legacy-data` used to default to `true` for good, and sealed
runtime data (OAuth grants) was re-sealed only by a DEK rotation. The property is now
unset by default. The same startup pass re-seals named secrets nobody has read and, via
the new `SealedDataRotationParticipant.rebindAll`, OAuth grants on the generation they
are on. A pass that finds nothing left records it; unbound values that still appear
inside the settle period are accepted, and they are refused once the last pass at the end
of the period has found none either (see 12). An explicit `true` or `false` wins.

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
| Row from before the tags, never touched, deployment off until twice the period | refused, listed, one call repairs | `OldRow.afterTheWindowItNeedsConfirmation` |
| Old-version node edits late in the window, nobody reads the secret | tagged by the last pass, not refused | `TheLastPass.coldEditIsTaggedByTheLastPass` |
| Period over, last pass not finished | still accepted (and the read asks for the pass); the listing agrees | `TheLastPass.nothingIsRefusedBeforeTheLastPass` |
| Last pass recorded | every node refuses a list without a valid tag at once | `TheLastPass.afterTheLastPassEveryNodeRefuses` |
| Node starts after the deadline, pass not recorded | that start runs it | `TheLastPass.aLateStartRunsTheLastPass` |
| Last pass began early, or a row could not be tagged | nothing recorded, owed again, repeated | `TheLastPass.anUnfinishedPassRecordsNothing`, `VaultBindingMigrationTest` |
| Record of the last pass removed or damaged | damaged counts as recorded; removed reopens until twice the period at most | `TheLastPass.theRecordOfTheLastPassCannotBeUsedToReopen`, `theLastPassIsOwedForOneMorePeriodOnly` |
| List changed or tag removed after the window | refused | `ChangedOutsideEddi` |
| Tag and list taken from another row | refused | `NewRow.tagsAreBoundToTheRow` |
| Old-version node edits or creates inside the window | accepted and tagged | `MixedCluster` |
| Old-version node edits after the last pass | refused until confirmed; the edit is kept | `MixedCluster.oldNodeAfterTheWindow` |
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
| No tag key stored and the master key check does not open | every row refused, tagged or not; the two named calls repair it | `Unusable.aMasterKeyCheckThatDoesNotOpen` |
| Metadata entry that holds no text | damaged, not missing: refused, `adopt-master-key` replaces it | `Unusable.aKeyEntryWithoutText`, `aRecordWithoutText` |
| Record with a field that is not text | that row alone refused in every mode; storing it again repairs it | `UnreadableRecord` |
| Tag key stored but does not open | every row refused, tagged or not; `adopt-master-key` is the way back | `Unusable.anUnusableKeyRefusesUntaggedRows` |
| Database does not answer, nothing loaded yet | every row refused with "try again"; ends by itself | `Unusable.aStoreFailureRefusesUntilTheStoreAnswers` |
| Database does not answer on a running node | verified rows keep resolving | `Unusable.aRunningNodeKeepsWhatItLoaded` |
| List with an entry that is not text | that row alone refused and marked; a grant edit repairs it | `MalformedList` |
| Tag key replaced (`adopt-master-key`) | every list tagged anew by that explicit admin action, no new window | `ReplacedKey` |
| Server that still holds the replaced key | leaves the record and the new tags alone | `ReplacedKey.aNodeWithTheReplacedKeyOverwritesNothing` |
| Store that by its type keeps no metadata | nothing recorded, untagged rows handed out with one warning | `NoMetadata` |
| Unbound named secret nobody reads; unbound OAuth token | re-sealed by the startup pass | `VaultUnboundRetirementTest.passResealsEverything`, `ConnectionGrantResealerTest` |
| Clean pass, period over, last pass clean | unbound refused, on every node | `retiresAfterTheLastPass` |
| Unbound value written late in the period, nobody reads it | re-sealed by the last pass, not refused | `anOlderNodeWritingLate` |
| Unbound value read inside the period | accepted; the read writes no vault metadata | `aReadInsideThePeriodChangesNoRecord` |
| Last pass leaves a value, or began before the period ended | nothing recorded, owed again | `anUnfinishedLastPassIsRepeated`, `aPassAcrossTheDeadlineIsNotTheLastPass` |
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

**12. The end of the settle period is a pass, not a timer.** A grant edit or a sealed
value that a node of the previous version wrote late in the period, on a row nobody read
before the deadline, used to be met for the first time after it and refused. Now the end
of the period starts one more pass over everything (`VaultBindingMigration` waits for
the deadline in a virtual thread and takes a ten-minute claim; a node that finds the
pass claimed stands back and walks the rows itself only if the records then still say a
pass is owed. An unfinished pass is repeated after 1, 5, 15, 60 and 60 minutes, and then
hourly for as long as grant lists are owed; a start after the deadline runs it too, and
a read that meets such a row asks for it). Refusal starts when that pass has finished and recorded so
(`vault-grant-binding-final`, `vault-unbound-data-retired-final`, both signed). A pass
counts as the last one only if it began after the period had ended and left no row
untagged or unbound. `enforce` and an explicit `accept-unbound-legacy-data` are
unchanged: they never wait.
For grant lists the pass is owed for one more period at most. Without that bound,
taking the record of the last pass away (or putting an earlier copy of the vault
metadata back) would have made the pass look owed for ever, and a changed list would
then have been tagged long after the upgrade. Both instants come from the signed
"since" record, so nothing written to the database moves them. For unbound values no
such bound is added: an absent record already means "accept" there by design, and
`=false` is the setting that does not depend on the database. Reading an unbound value
no longer withdraws the record, so an allowed read does not depend on a metadata write.
`adopt-master-key` opens no window of its own (see 17).

**13. More review follow-ups.** The MCP session check also matches the endpoint below
`quarkus.http.root-path`. The background re-seal of an OAuth grant writes only if the
row still holds the access-token IV it read, besides the version: a grant that was
disconnected and linked again starts at the same version (`updateSealedTokens`, MongoDB
and PostgreSQL). Sharing and ownership transfer check the caller's authority over the
resource before the directory is asked who an address belongs to, so the refusal that
names the candidate accounts reaches only somebody who may share it; the wording for
two accounts holding the same verified address no longer speaks of a sign-in name.
Confirming one grant drops cached values before the grant is read back, and also when
a repeated call finds it verified already. The legacy SSE transport's first-use rule is
documented. The Secrets page uses the shared `Button`.

**14. The worker's question has three answers; a confirmation answers with what it wrote.**
Whether a last pass over the grant lists is still owed is now asked in two ways. A read
keeps its answer at once and stays closed when the record cannot be read. Whoever runs
the pass gets `OWED`, `NOT_OWED` or `UNKNOWN` (`VaultSecretProvider.LastPass`): a pass
that failed, or a record that could not be read, is `UNKNOWN`, and the pass then goes on
at its longest interval (hourly) instead of stopping. It stops only on `NOT_OWED`, which
comes from the record of the last pass or from the clock (twice the period). A repeat
logs a failure once per run of failures and a report only when it differs from the last.
`POST …/admin/accept-stored-grants` answers with each grant exactly as it was confirmed
(taken at the write, not read again). Each secret is confirmed by its own write, so a
call that fails part-way now answers `500` and still lists what it had confirmed, since
a repeat finds those verified and does not name them; the restore guide says so and
points to the `[SECURITY]` log lines for an answer that was lost.
`POST …/{key}/grant/accept` drops the cached value and grant of that one secret, on
every node, with the existing single-secret event, instead of everything.

**15. Two more follow-ups.** A row the last pass refuses only because the record of
the last pass could not be read at that moment leaves the pass unfinished, so it is
repeated instead of ending the window over a row it never tagged; a row refused because
that record is really there stays refused. When `adopt-master-key` tags the grant lists
anew and that stops part-way (or a list changes under it), the adoption's own handler
logs the way back as before, and the answer now carries `grantsNeedConfirmation: true`
with a sentence naming `accept-stored-grants`; what was tagged stays tagged.

**16. A key that does not open, lists that are not text, and who confirmed.**
- `auto` now tells a tag key that is stored but does not open from a store that keeps no
  metadata. In the first case every secret is refused, tagged or not, with the way back in
  the message and one `[SECURITY]` line. A database that does not
  answer is reported as that and not as a damaged key.
- `adopt-master-key` returns the grants it tagged anew (`accepted`, `unresolved`, as
  `accept-stored-grants`) and says to restart every other server: each reads the key once.
  Reading it again on a failed check was considered and left out, because it would not
  cover what such a server writes.
- `eddi.vault.grant-binding` is read once at startup, and an unknown value stops the start.
- A grant list with an entry that is not text is refused and marked on its own; the
  listing, the bulk confirmation and the passes go on, and `PUT …/grant` replaces it (a save
  in the Manager's access dialog does too when the entry is `null`).
- A session of the older MCP transport is recorded for its first caller only once the
  endpoint accepted the message, and ids over 256 characters are refused.
- Every confirmation names its actor in the log and in the audit ledger
  (`vault.grant.confirm`).

**17. When a check cannot be made, and what an adoption leaves open.**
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
  after. Edits and confirmations are recorded before cached values are dropped.
- The Manager's access dialog says when stored destinations could not be read and were left
  out, and saves "no restriction" for such a secret only when that is chosen.
- Storing a value for a space secret whose grant awaits confirmation works and says so in the
  warnings header. Agent setup and `POST …/grant/agents/{agentId}` answer such a secret with
  the reason and the way to confirm it instead of an internal error.
- Inside the upgrade period a tag that cannot be written no longer fails the read that the
  period allows; the row is tagged at a later read or pass.
- `grantsNeedConfirmation` in the answer of `adopt-master-key` follows from the stored secrets,
  so repeating an interrupted adoption still says what is left to confirm.
- Both stores' guarded writes agree that a list holding `null` is neither an absent nor an
  empty list.

The Manager loads the Platform Operator's prompt on demand, which keeps every page's first load within its budget.

### Design decisions

- **Time, not membership, ends the window, and a pass, not the clock, starts the
  refusals.** The cluster knows its live members, but a node of the previous version
  does not advertise a version, and a single node has no cluster. A period is simple to
  state and to change; the pass at its end is what makes "finish the rollout within
  the period" sufficient for rows nobody reads.
- **The last pass is a waiting thread, not a stored schedule.** It runs once per
  deployment; a system schedule would add a stored, listed, reserved-name schedule for
  that. Correctness does not depend on one node running it: every write is guarded on
  what was read.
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
| 2026-12-25 | A secret's grant lists are believed only with a keyed tag; rows from before are tagged during a 24 h settle period and by a last pass at its end, after which a list without a valid tag is refused until an administrator confirms it | The ciphertext was bound to its row, the grant lists were not | AAD over the grant (needs the DEK and a re-seal on every grant edit; a mixed cluster would make secrets unreadable); one tag over both lists (broken by two concurrent legitimate edits); flipping `accept-unbound-legacy-data` to false (breaks upgrades) |
```
