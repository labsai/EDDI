## 🐛 fix(oversight,import): autonomy descriptor, channel deciders in GDPR, import and secret-scrub correctness (2026-12-12)

**Repo:** EDDI (`fix/conversation-hitl-scheduling-2`)

Split out of `fix/conversation-hitl-scheduling`; these fixes touch none of that branch's files. Each
fix has a unit test that fails without it.

### Approval oversight and GDPR

- **Review follow-ups.** The applied agent version of an autonomy recommendation comes from the
  save's own `Location` answer, not a second lookup another writer could change. Each catch-up step
  of an import rollback reads the descriptor afresh, so a grant revoked between two steps is not
  put back.
- **Applying an autonomy recommendation advances the agent's descriptor.** The in-process save never
  passed the HTTP filter that moves it, so the next save of the agent failed, and once the new
  version was deployed the deployment status listing failed. `IRestAgentStore.advanceDescriptor`
  (not an endpoint) is now what in-process savers call; it keeps `ChangeKind.UPDATE`.
- **GDPR erasure and export cover decisions made over MCP and Slack.** Their decider is recorded as
  `mcp:<user>` or `slack:<slackUserId>`; erasure pseudonymises those rows too (and the same forms in
  audit-sample reviewers and autonomy actors), and the export includes them, with the owner of a
  conversation the person decided in masked as for every other row. Pending rows are left out of
  the export and are pseudonymised with their settlement version raised, so a settlement that read
  the decider before the erasure cannot put it back. The MongoDB decider read treats a limit of 0 or
  less as no rows, as PostgreSQL does.
- **An analytics rebuild after an erasure keeps channel deciders erased.** Each channel form gets its
  own keyed pseudonym, and erasure writes the forms to the erased-subject record next to the user id:
  a rebuild re-reads the ledger, which names the decider in the channel's form, and used to store
  that form again (a Slack form cannot be traced back to the user id). A Slack decider is matched by
  its Slack user id. Erasures made before this change do not record the channel forms: run them
  again to cover decisions made over MCP or Slack.

### Import and secrets

- **The snippet name map of a merge import uses the snippet's current version**, so a descriptor that
  an earlier merge left on an old version no longer makes the next merge or sync of that snippet
  write against a stale version and get refused. (Moving the descriptor on a merged update is
  main's, since #1619.)
- **A merge import no longer matches a deleted resource** (it failed with 500 after touching other
  resources); the archive's copy is created anew. **A rolled-back import moves the descriptor** to
  the version it restored, one version at a time, so the next save over HTTP is not answered with
  an error. Only the last step records the `ROLLBACK` change; the steps before it catch up with
  `ChangeKind.NONE`, so a restore writes one change-log record. This sits behind `main`'s own
  rollback guard (#1633: a descriptor that already names a newer version is left alone), which
  still rewrote the descriptor in place at its old version; `main`'s test of that guard now expects
  the stepwise `updateDescriptor` calls instead of `setDescriptor`.
- **Scrubbing a secret out of a stored typed record changes values only**, never field names, so the
  record reads back with all its fields (a persisted HITL tool-call pause included).

### Docs

`hitl-oversight.md` (channel forms in erasure, export and rebuild).

## Descriptor advance keeps a concurrent sharing revoke (2026-12-13)

- `IDocumentDescriptorStore.advanceDescriptor` carried the owner, visibility and grants it had read into the next descriptor version, while a sharing change is written in place on the version it read and does not move the version guard. A revoke committed between the read and the write ended on the superseded version only, and the revoked grant came back. After the move lands, the superseded version's sharing is read again and, when it differs from what the move carried, applied to the new version. A revoke landing after that read targets a version that is no longer current, which `ResourceSharingService` already reports as not applied.
- The sharing-preservation rollback test now stubs the version-4 descriptor read and asserts the final `ROLLBACK` update ran with the current sharing.

## Descriptor reconciliation merges instead of overwriting; scrubTyped renames data keys (2026-12-14)

- `IDocumentDescriptorStore.advanceDescriptor` now applies only what changed on the superseded version since the read (grants revoked, added or re-levelled; owner, space and visibility only while the new version still holds what the move wrote), so a revoke made on the new version is never undone. Regression test in `DocumentDescriptorAdvanceTest`.
- `SecretValueScrubber.scrubTyped` now scrubs the keys of maps held as data (a property map, an `Object` value) while still keeping the type's own field names, so a secret held only in a nested key of a checkpoint property is redacted. Regression test in `SecretValueScrubberTest`.

- **Embedded JSON keys in typed scrubs.** A typed scrub (`scrubTyped`, used for persisted pending tool calls) now also scrubs the keys of JSON held inside a string value, such as a paused tool call's raw arguments; only the typed bean's own field names are kept.

- **Sharing reconciliation re-reads before it writes.** `keepSharingChangedMeanwhile` reads the moved descriptor once more right before its whole-descriptor write and redoes the merge when its sharing changed meanwhile, so a revoke made in that gap is not restored. The store has no compare-and-set, so a change landing between that read and the write remains possible, as for every sharing writer.
