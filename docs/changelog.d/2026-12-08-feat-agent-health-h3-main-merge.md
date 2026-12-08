## Agent Health h3: merged main (with #1388), CodeRabbit round on 26d5d20 (2026-12-08)

**Repo:** EDDI · **Branch:** `feat/agent-health-h3`

The parent PR #1388 (`feat/agent-health-h2b`) landed on `main` as one squash commit. This branch merged the final h2b first, then `main`, so the diff against `main` is this PR's package only.

- **Merge**: `docs/gdpr-compliance.md` keeps main's item 19 (configuration change history), and the session outcomes become item 20. `RestAgentStore` runs both `HealthConfigValidator` and main's `requireMayAuthorProvider`. The import rollback deletes descriptors with main's `ChangeKind.ROLLBACK`. Operator revision 96 (main 95 + 1, since this branch's prompt differs) with a refreshed fingerprint; the prompt lineage is the union of both sides.
- **Outcome store revisions**: a newly inserted row starts at a random revision (`HealthOutcomeRevision.firstOfNewRow`) instead of 1, so a session key that is deleted and inserted again never repeats a revision a stale evaluation holds. That evaluation's fenced write or delete can no longer match the new row.
- **Insert fence**: `upsert` inserts new sessions only while the conversation is still as observed. Two cases withhold the inserts: an observed session of the same call lost, or a session the evaluation did not observe is stored now. In the second case every session of the conversation is made due. Inserts go in session order and stop at the first refused one. PostgreSQL does this in one transaction under a per-conversation advisory lock. MongoDB reads the sessions again after inserting and makes the conversation due when one appeared meanwhile.
- **MongoDB observed writes**: one `updateOne` per observed session, decided by its own matched count. This replaces the bulk write plus write-id read-back, which counted a written row that another evaluation then replaced as lost. A write-concern error of the inserts is rethrown instead of reading as success.
- **MongoDB pending-mark removals**: trims and the replay's removals take turns under an expiring lease (`pendingmarks.removal` in `healthrollupstate`, 60 s). Two shutdowns can no longer each delete a different half of the same surplus, and a replay can no longer remove newer marks between a trim's count and its delete.
- **Rollup**: the self-heal runs after the drain, and only while the pass's bound has not passed, so a slow self-heal cannot take the drain's reserve. What it marks is drained right after it, within the same deadline (by the next pass when none is left), so a late row is counted when its dirty day is drained (`HealthLateWriteWindowTest`). The docs now say how far the 90 s can stretch and that the scheduler's fire timeout is not an end bound.
- **Connection import (reliance)**:
  - An editor's import relies on an existing connection like any skip. Over a create still in flight it waits, then answers 409.
  - After a 409 create, the import relies only on what the name lookup resolves, never on the claim alone, and answers 409 if the name stays unresolved.
  - A failing name lookup fails the import instead of skipping.
  - Connections are coordinated before snippets, so a withdrawal conflict comes before a merge updates a live snippet.
  - A rollback takes its reliances back only after every compensation and config delete succeeded. Otherwise it keeps them, with a WARN.
  - A connection whose document delete fails keeps its descriptor.
  - [`connections.md`](../connections.md) describes the manual recovery of a withdrawal stranded by a crashed rollback.
- **Docs**: `IRestImportService` separates the agent write's final version read from a save that lands after it (an error, not 207).
- **Tests**: `HealthOutcomeStoreContract` (recreated key, lost update, unobserved session, unobserved delete), `MongoHealthOutcomeStoreTest`, `MongoHealthOutcomeStoreTrimIT`, `HealthRollupServiceTest`, `HealthOutcomeEvaluatorPendingMarksTest` (longer grace for the trim-order case), `RestImportServiceConnectionsTest`.

- **Second round (review of `4353d6b`, CI on it)**: main merged again (#1499 took operator revision 96, so this branch is 97; the prompt lineage is regenerated through 97 and kept as a union).
  - The rollup drains again right after the self-heal, within the same deadline, so a late row is counted when its dirty day is drained: right after the self-heal, or by a later pass when the first drain used the whole deadline (`HealthLateWriteWindowTest`). The first drain stops a self-heal slice (10 s, or an eighth of a shorter pass) before the bound, so a busy queue cannot starve the self-heal. A day deferred in the first drain is not retried in the second.
  - `list_agent_health_sessions` answers its refusals with a stable text per code instead of echoing the response's message (`McpToolErrorLeakScanTest`). `session:` is classified as a row id in `ReservedPrincipalsTest`.
  - The session drill-down returns no next cursor where the next offset would overflow (CodeQL `java/tainted-arithmetic`).
  - Connection import: a claim-store outage in `RestConnectionStore` is a 503, not a 400, and an import fails on it instead of skipping the connection. The MongoDB claim lookup reads the primary at majority. A rollback that could not remove a config keeps the connections it created as well. The archive's agent settings run through `AgentStore.validateSettings` (presentation included) before the first write.
  - `existingConversationIds` returns every requested spelling of an existing id, on both stores, so the orphan sweep never takes a differently-cased id for a missing conversation.
  - `HealthConfig` copies its maps in and out; `HealthSessionEvaluator` starts a session's times from a row; the PostgreSQL upsert treats a missing observation as empty; the claim-store unit test verifies every result set is closed.

  - From the review body: an upgrade that fails after it may have written keeps the connections it created and its reliances (only the pre-write 409 releases them); an interrupted rollup pass fails instead of reporting an empty pass; the MongoDB trim counts and selects on the primary; docs for `outcome-feed-overlap: 0`, the crashed-withdrawal recovery by state, and the import endpoint's best-effort rollback; several tests made deterministic or more exact.

  - Third round: an upgrade whose connection phase fails (a second connection's claim returning 503) has not started writing, so its rollback removes the connections it created (claim-aware) instead of keeping them; `fireHealthRollup` parks the interrupt flag before it writes the FAILED fire log and restores it after, as the other fire kinds do. The rollup duration is recorded once per pass, after both drains, not once per drain.

Not done here: a withdrawal stranded by a crashed rollback still needs the manual recovery above. Finishing it automatically needs a withdrawal start time in both claim stores. Also deferred: a primary read for the upgrade's pre-write version check (`readStoreVersion`; the resource store API has no primary-read option) and a conditional back-off in `IHealthOutcomeStore` (a back-off can postpone a due time a newer transition set; the session is still judged, only later).
