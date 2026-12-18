## Discord: merge of main and review round 5 (2026-12-12)

**Repo:** EDDI · **Branch:** `feat/discord-d2`

Merged `main` again (email sender roles); the MCP tool count is 136 (`register_discord_commands` on
top of main's 135) and the operator revision is main's plus one.

- **HITL observers keep the org.** `HitlPauseCommittedEvent` and `HitlResumeCompletedEvent` now carry
  the org binding of the thread that fired them (captured at construction, the firing site); the
  Discord observers run under it, so the outcome post and the replacement approval card can read the
  org-scoped conversation mapping in multi mode.
- **An obsolete thread lock is replaced atomically.** `ChannelTargetRouter.replaceThreadTarget`
  replaces the lock only while it still holds the target that was read; the loser of a race routes to
  the winner, as for a first claim. `ChannelTarget` compares by type and target id so a shared cache
  can compare-and-set it.
- **Replies that outlast the interaction token** recheck the 14 minute window before every chunk and
  send the unsent rest with the bot token.
- **Chunker:** backticks that continue a source line cut by an earlier chunk no longer open a fence.
- **Global rate limit:** the longest `Retry-After` of overlapping global 429s wins.
- **Key disagreement and an unavailable GDPR service** log the user id a dropped deauthorization needs;
  `eddi_discord_key_disagreement_total` is registered at startup so the first one is a visible step.
- The Kubernetes dashboard split is balanced on each part as written, shared fields and links included.
