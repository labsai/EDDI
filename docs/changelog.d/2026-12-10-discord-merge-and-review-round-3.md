## Discord: merge of main and the review of b5158f7 (2026-12-10)

**Repo:** EDDI · **Branch:** `feat/discord-d2`

### What changed

- **Merge.** `origin/main` merged into the branch (no rebase). The MCP tool count is 132 (main's 131
  plus `register_discord_commands`); the operator revision is 103 with the lineage the union of both sides.
- **Replacement claims name the discussion they replace.** A command that replaced a finished group
  discussion took the thread with an id-less claim. When the recheck found the old discussion waiting
  again and the link could not be put back (a cache outage), the old discussion's id was lost and, once
  the claim was stale, a new discussion started next to it. The claim now carries the replaced id
  (`newClaim(linked)`), so the next command judges that discussion again.
  `DiscordGroupThreadsTest.aFailedRestoreKeepsTheOldDiscussionReachable`.
- **Dashboard parts fit the apply budget.** The two Kubernetes parts of the Full Metrics Reference
  were still over the 245,000 escaped-byte limit with the Discord row (no row boundary could balance
  them). `scripts/sync-monitoring-assets.py` now writes an object of scalars (`gridPos`, `datasource`)
  on one line in the parts, and places the split on the escaped size of the written copy. All panels
  are kept; the parts escape to about 240 KB and 230 KB.

### Second merge of main (2026-12-10)

- `origin/main` merged again (the attachment quota reservations and the email approval gate). The operator
  revision is 104 (main's 103 plus this PR's prompt change); the Discord block in the operator prompt is
  now a one-line pointer to the `discord` docs page, to stay inside the 125,000-character budget.
- `RestDiscordWebhook` and `RestDiscordCommands` carry `@OrgBound` like the Teams and Slack resources
  (`OrgEntryPointBindingTest` requires every entry point to declare its plane).
- `DiscordInteractionHandlerTest.anOutageOfTheTargetCacheIsReported` expects the edit of the deferred
  message, which is how a command run inside a thread answers.
