## Discord: review round 9 (2026-12-13)

**Repo:** EDDI · **Branch:** `feat/discord-d2`

- **Group threads.** A failed continuation no longer posts the earlier round's synthesis as its
  answer: the outcome is checked first and the failure notice goes out instead.
- **Approval cards.** A resume the engine accepts and then drops (its cluster fence could not be
  raised, reported through `onSkipped` without an exception) now corrects the card to "not applied"
  and deletes this card's record, on the Discord executor, so the decision can be made again.
- **Circuit breaker.** After the cooldown only one call is admitted as the recovery probe
  (`DiscordCircuitBreaker.admit`, used by the send path; `allows` stays read-only). A probe that never
  answers is renewed after a 30 second lease.
- **Routing.** `ChannelTargetRouter.replaceThreadTarget` stores the proposed lock (or takes the
  winner's) when the entry expired after three lost replacements, instead of returning an unstored one.
- **Chunker.** A partial source line that starts like a closing fence does not close the fence.
- **Metrics.** The interaction outcomes and the failed card correction are registered at zero at
  startup, so the first refusal and the first failed correction are visible to `rate()`.
- **Docs and UI.** The erasure runbook says the erasure also takes activity created after the
  deauthorization event; the events URL hint in every locale says it is required, with an Application
  Deauthorized subscription, when automatic erasure is on.
