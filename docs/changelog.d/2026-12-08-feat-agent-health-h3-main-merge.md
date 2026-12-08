## Agent Health h3: merged main (with #1388), CodeRabbit round on 26d5d20 (2026-12-08)

**Repo:** EDDI · **Branch:** `feat/agent-health-h3`

The parent PR #1388 (`feat/agent-health-h2b`) landed on `main` as one squash commit. This branch merged the final h2b first, then `main`, so the diff against `main` is this PR's package only.

- **Merge**: `docs/gdpr-compliance.md` keeps main's item 19 (configuration change history), and the session outcomes become item 20. `RestAgentStore` runs both `HealthConfigValidator` and main's `requireMayAuthorProvider`. The import rollback deletes descriptors with main's `ChangeKind.ROLLBACK`. Operator revision 96 (main 95 + 1, since this branch's prompt differs) with a refreshed fingerprint; the prompt lineage is the union of both sides.
- **Outcome store revisions**: a newly inserted row starts at a random revision (`HealthOutcomeRevision.firstOfNewRow`) instead of 1, so a session key that is deleted and inserted again never repeats a revision a stale evaluation holds. That evaluation's fenced write or delete can no longer match the new row.
- **Insert fence**: `upsert` inserts new sessions only while the conversation is still as observed. Two cases withhold the inserts: an observed session of the same call lost, or a session the evaluation did not observe is stored now. In the second case every session of the conversation is made due. Inserts go in session order and stop at the first refused one. PostgreSQL does this in one transaction under a per-conversation advisory lock. MongoDB reads the sessions again after inserting and makes the conversation due when one appeared meanwhile.
- **MongoDB observed writes**: one `updateOne` per observed session, decided by its own matched count. This replaces the bulk write plus write-id read-back, which counted a written row that another evaluation then replaced as lost. A write-concern error of the inserts is rethrown instead of reading as success.
- **MongoDB pending-mark removals**: trims and the replay's removals take turns under an expiring lease (`pendingmarks.removal` in `healthrollupstate`, 60 s). Two shutdowns can no longer each delete a different half of the same surplus, and a replay can no longer remove newer marks between a trim's count and its delete.
- **Rollup**: the self-heal runs after the drain, and only while the pass's bound has not passed, so a slow self-heal cannot take the drain's reserve. The days it marks are the next pass's. The docs now say how far the 90 s can stretch and that the scheduler's fire timeout is not an end bound.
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

Not done here: a withdrawal stranded by a crashed rollback still needs the manual recovery above. Finishing it automatically needs a withdrawal start time in both claim stores.
