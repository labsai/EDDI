## Discord: review round 11 (2026-12-14)

**Repo:** EDDI · **Branch:** `feat/discord-d2`

- **Group threads.** A continuation refused for the month's budget says so (`budget_refused`) instead of
  "still running". A continuation that fails after the waiting caller timed out is now reported by the
  worker (once; the listener still suppresses a failure the engine already reported). An agent no longer
  takes a thread whose group discussion is still going or unreadable after the group was removed from the
  binding.
- **Delivery.** A paused turn that produced no text posts only the approval notice, not the "completed
  without output" placeholder. The chunker keeps whitespace that ends a long line inside a code fence.
- **Metrics.** `decision_failed`, the skipped-deauthorization `other/key_disagreement` event, every
  thread source and `budget_refused` are registered at zero; the docs and the dashboard say when a request
  counts `missing_header` and that the breaker refuses only new bot-token calls.

## Discord: current-docs check and independent review, re-applied after round 11 (2026-12-17)

**Repo:** EDDI · **Branch:** `feat/discord-d2` · PR 1601.

**Current Discord docs.** Read on 2026-12-07 at `docs.discord.com/developers`, including every
changelog entry from 2025-01-01 on. Nothing this adapter calls is outdated:

- API `v10` is the newest released version.
- The Ed25519 interaction check, callback types 4/5/7/9 and the 3 s / 15 min windows are
  unchanged.
- `dm_permission` is deprecated for `contexts`; neither is sent for guild commands.
- The review modal uses the Label component (2025-08-25) with no `label` on its inputs.
- Classic button rows still work without `IS_COMPONENTS_V2`.
- The thread payload and the rate-limit headers are current.
- None of the 2025–2026 deprecations touches what the adapter calls.

The docs do not state the interaction token's format, or what `authorizing_integration_owners`
holds on a click of a bot-token message, so both are left for the first live run.

**Independent review (2026-12-07), re-checked against rounds 4–11.** It found nine minor findings.
Six were already fixed on the branch by the time this was re-applied:

| Finding | Fixed by |
| --- | --- |
| Pause placeholder | round 10 |
| Per-bot global 429 | round 6 / global deadline |
| Thread failure blamed on permissions | round 4 / round 6 |
| Blank last chunk | round 6 |
| Single recovery probe | round 9 |
| Old commands stay registered (docs) | round 8 |

The other three are fixed here:

- **A fresh conversation that ends again** answered with the generic error text and an error-level
  log. It now gets `CONVERSATION_ENDED_TEXT`.
- **The edited answer from the review modal was trimmed**, losing deliberate indentation. It is now
  kept as typed; only a blank one counts as none.
- **Three tests could not fail.** The observer's `never()` verifies after `deliver`, which has no
  path to the card, were one problem. The fix is a test through `onResumeCompleted` with a paused
  snapshot and bookmark. `foreignRoute` passed only because its integration had no platform
  config. It now uses a complete integration bound to another channel, and asserts the reply.
