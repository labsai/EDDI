## Discord: review round 10 (2026-12-14)

**Repo:** EDDI · **Branch:** `feat/discord-d2`

- **Group threads.** A negotiation that ends in agreement (no synthesis phase) posts its decision as
  the round's answer. A lost link-write reply whose read-back finds a follow-up's claim on the new
  discussion counts as linked and no longer cancels it. An unreadable continuation claim is counted
  as `cluster_unavailable`, not `failed`.
- **Delivery.** A command's answers and approval card use the binding the router holds now, so a
  connection an operator replaced after admission is the one used; a binding that no longer admits the
  command is refused before a thread is opened. A blank agent reply settles the deferred response with
  a short notice instead of leaving it on "thinking".
- **Rate limits.** `DiscordRestTransport` takes a place in a bucket at admission (one per call, held
  until its answer), and admits a single probe once a window has reset, so concurrent calls cannot
  both take the last remaining request.
- **Chunker.** A closing fence whose trailing whitespace spans a cut still closes the block.
- **Metrics.** The bounded refusal reasons, API route/outcome pairs and group outcomes are registered
  at zero at startup, so the first refusal or delivery error is visible to `rate()`.
- **UI.** The interactions and events URL hints say to add the `quarkus.http.root-path` prefix when
  EDDI runs under one without a stripping proxy (all locales).
- **Dead local.** `awaitCapacity` no longer declares an unread `reserved` variable.
