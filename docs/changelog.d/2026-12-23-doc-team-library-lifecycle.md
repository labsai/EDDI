## Team libraries: leavers, contributor erasure, orphaned teams (2026-12-23)

**Repo:** EDDI (`feat/doc-team-library-lifecycle`) — WP-5b.3 of the document plan.

**What changed**

- **Startup guard.** `eddi.documents.team-library.on-contributor-erasure` = `keep` or `delete`, without a default.
  With the team library on and the value missing or invalid, EDDI does not start and names the property and both
  values. With the team library off (the default) nothing is checked.
- **Erasure of a contributor.** `TeamContributionsGdprParticipant`: `keep` leaves the documents with the team and
  pseudonymizes the contributor (`teamDocumentsRetained`); `delete` deletes them (`teamDocumentsDeleted`). In both, the
  person also goes as approver, as the one a document was added for, and as the uploader the file and its views record.
- **`reviewItems`.** `IGdprParticipant` can list what it kept; `GdprDeletionResult` and the MCP tool `delete_user_data`
  return the list. The compliance entry records only how many there are.
- **Leavers.** The grants a conversation holds on documents of a team its user has left are withdrawn when the user's
  own token next reaches the conversation: before an LLM task, and before a file is downloaded.
- **Orphaned teams.** Team libraries are now registered with their team. When the team no longer exists the documents
  are for administrators only, and are deleted after `eddi.documents.team-library.orphan-grace-days` (90).
- **Team retention.** The team setting `retentionDays` (and the operator's bound) is enforced by the
  `document-library-reaper`; an active team document shows its `expiresAt`.
  The team settings form in the Manager says so now, instead of that nothing is deleted yet.

- **Fixed:** on MongoDB, listing the known teams without a search text failed as soon as one person in the user
  directory was in no team. No team could then ever be told to be gone, and an administrator's empty team search found
  nothing.

A document's summaries and summary jobs go with it on each of these deletions; the two attachment store ITs now
assert it (`LibraryStoreContract`).

**After review**

- The purge of a gone team's library deletes only documents that were in it when the grace period started, as a
  condition of the delete in both stores (`deleteLibraryDocumentSavedBy`). Noting a team no longer ends a grace
  period; a successful add or move starts it over. The team's retention rests while a period runs.
- A lookup cannot answer "gone" for a team that signs in while it is asked.
- A failed grant withdrawal stops the LLM task, and answers a download or structure request with 503.
- Under `delete`, blob deletions and job removals still owed are pending removals of the erasure guard, so a retry
  keeps failing until they are done (`TeamDocumentCleanup`).
- A view stored while its uploader is erased records nobody (both stores).
- The Manager says when kept documents still need review, also when every counter is zero.
- PostgreSQL withdraws a leaver's grants through the indexes instead of scanning the attachments.

- A revision after a rejected answer (`REVISE`) checks the team grants first; when that fails, the rejection applies
  as it is. A turn whose token was withheld still withdraws a leaver's grants.
- A pending removal of an erasure removes and clears nothing while the document is still there.
- Without a decision for `on-contributor-erasure`, documents an earlier `keep` erasure pseudonymized also fail the step.
- An orphaned team's documents show no `expiresAt`. The Manager counts `additionalDeleted` as something found. It shows the number
  of deleted team documents.
- A purge that lost its lock's lease deletes nothing; a withdrawal leaves a document that moved meanwhile alone
  (MongoDB), and also removes a grant row committed while it waited (PostgreSQL).

**Not in this change:** erasure of the workspace handoff records (WP-7.4), and what the Platform Operator says about
team libraries (WP-5b.5).

See [GDPR](../gdpr-compliance.md#documents-added-to-a-teams-library) and
[Workspaces](../workspaces.md#team-document-libraries).

```decision-log
| 2026-12-23 | `on-contributor-erasure` has no default; the team library does not start without it | Keeping and deleting a leaver's documents are both defensible, and neither can be undone for the other | Defaulting to `keep`: a deployment would hold leavers' documents without anybody having decided it |
| 2026-12-23 | Review items are found again by the stored pseudonym, not remembered by the participant | Participants are singletons: nothing leaks between concurrent erasures, and a repeated erasure lists the same documents | Collecting the items during the erase |
| 2026-12-23 | A team counts as gone only when a working user directory that knows other teams knows nobody in it | The only evidence of a team is people's sign-in; an outage or a broken claim mapping must not delete a library | Also counting agents or groups filed in the space as proof that the team exists: they outlive a team |
| 2026-12-23 | Grants of leavers are withdrawn on the user's own token only | A turn of an approver or a schedule has no teams, which means unknown, not left | Pruning from the user directory's last-seen teams |
```
