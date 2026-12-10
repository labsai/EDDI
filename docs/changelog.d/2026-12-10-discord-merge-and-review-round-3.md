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
