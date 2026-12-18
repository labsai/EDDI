## Discord: merge of main and review round 4 (2026-12-12)

**Repo:** EDDI · **Branch:** `feat/discord-d2`

Merged `main` (held mail, reply review, organizations, document spend); the MCP tool count is 134
(`register_discord_commands` on top of main's 133).

- **Group rounds without an answer** are reported: a round that ends `NO_ANSWER` or `FAILED` posts a
  notice (a failure `onGroupError` already reported is not repeated) instead of silently "completed".
- **Group thread routing** confirms a not-found linked discussion on the primary before treating the
  thread as unlinked; a shared-state outage while a continuation starts answers `CLUSTER_UNAVAILABLE`
  instead of "still running".
- **Thread creation** failing on Discord's side (5xx, 429, network) is no longer blamed on missing
  permissions.
- **Guild admission** is checked on the binding that supplies the target, not only at triage.
- `DiscordMarkdown.oneLine` counts its ellipsis within the limit; the `circuit_opened` counter is
  registered at startup; the Manager's channel page reads every channel-type check
  case-insensitively; a deauthorization erasure that is not applied logs the user id it needs.
- Docs: root-path note for the endpoint URLs, pre-upgrade `discord:` username check, breaker and
  `bad_signature` wording, approval-card audience, permit lifetimes.
