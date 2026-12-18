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
