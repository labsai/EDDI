## Discord: the last review round, and the merge with the Teams channel (2026-12-09)

**Repo:** EDDI · **Branch:** `feat/discord-d2`

### What changed

- **Merge with `main` (Microsoft Teams, #1588).** Both channels keep their entries in the shared
  lists: the channel types, `ReservedPrincipals`, the cache registry (`CacheFactory`: both dedup
  caches, their peak rates and the fail-closed set), the MCP descriptions and tool counts (127), the
  operator prompt, the Manager's locale files and the Grafana dashboards. The Discord panels moved to
  ids 489 and 490 (Teams took 488, the health rollup 480 and 481), so `panelIdsAreUnique` holds.
  `ChannelConnectionCredentials` runs Teams' identity proof first, then Discord's application proofs.
  `ChatThreadConversations` exists on both sides; the Discord version (`createOrAdopt`, retiring the
  losing candidate) is kept and the Teams tests ride on it. The operator revision is 99.
- **Group thread links fail closed under `eddi.cluster.degraded.nonces=local` too.** The setting
  exists for replay protection that can tolerate a node-local answer; a claim granted from one node's
  copy during an outage is a second discussion in the thread. `CacheFactory` now refuses for
  `discord-group-threads` whatever the setting says.
- **A discussion that lost its thread is silent.** A start posts through a gate that opens only once
  the claim has been swapped for the discussion's id; a start that was superseded drops what the
  discussion had already said (before, it posted until the cancellation). The claim is also read once
  more right before the discussion is launched. What remains is the instant between that read and the
  launch: the group service has no fence of its own.
- **A continuation is fenced by its claim.** The round re-reads the thread's claim before it asks the
  service to continue: a claim that went stale while the round waited and was taken over by a command
  for another group means the round does not run (`outcome="superseded"`).
- **A refused card removes only its own record, atomically.** `ISlackApprovalRecordStore.deleteCard`
  deletes the record only while it carries the card's id (one conditional delete in MongoDB and in
  PostgreSQL); the Discord refusal uses it instead of a read followed by a delete.

### Open

- A link evicted by the standalone cache cap (100,000 links) before its seven days would let the next
  command start a second discussion. Recovering the link from the group conversation would need a
  thread reference on it in both databases; not done, and documented in `docs/discord.md`.
- The merge commit "Merge origin/main into feat/discord-d2 (fourth time)" (83759b83) carries an AI
  attribution in its message; strip it from the squash-merge message.

## Discord: review round 4 (2026-12-11)

Repo: EDDI, branch `feat/discord-d2`.

- A command that replaces a thread's linked discussion now re-reads it from the primary (new `readGroupConversationFromPrimary`, backed by `IResourceStorage.readFromPrimary`) while holding the replacement claim, so a lagging replica that still shows `COMPLETED` cannot let a paused discussion lose its link.
- `RestDiscordCommands` accepts the channel type in any casing, like the channel store.
- The Discord permission path is relative (`integrations/discord/*`), as Teams', so it matches under `quarkus.http.root-path`.
- `docs/discord.md`: the events endpoint is required with `erase-on-deauthorize`; `erasure_unproven` and `erasure_failed` are documented with the manual GDPR recovery.
