## Discord: CI fixes and the review of f4714be (2026-12-09)

**Repo:** EDDI · **Branch:** `feat/discord-d2`

### What changed

- **CI.** `python scripts/sync-monitoring-assets.py` regenerated the two Kubernetes copies of the
  Full Metrics dashboard: the Discord panels had grown the source until part 2 escaped to more than
  the client-side `kubectl apply` budget, and the checked-in parts were no longer what the script
  writes (`Deployment Manifests`, `DeploymentManifestsTest.dashboardConfigMapsFitClientSideApply`).
  `DiscordGroupThreadsTest` imports `AtomicInteger` (`ImportStyleTest`).
- **Group thread links.** A replacement now rereads the discussion while it holds the thread's claim:
  a continuation that paused the old discussion for a reviewer (and restored the same id) in the
  meantime keeps the thread instead of being replaced. A cache outage while linking a started
  discussion is told to the user (`CLUSTER_UNAVAILABLE`) and cancels the discussion, instead of
  failing silently. The output gate drains its backlog in order: a reply that arrives while a phase
  header is being sent joins the same queue.
- **Thread targets.** Discord gets its own `discord-thread-targets` cache (NATS bucket
  `DISCORD_TARGETS`): fail-closed whatever `eddi.cluster.degraded.nonces` says, and kept for seven
  days like the group link instead of the other channels' 24 hours. While the shared state is
  unreachable a command is answered with the cluster notice and runs no turn. After the lock is gone
  a plain follow-up continues the thread's linked group (when the integration still binds it) rather
  than routing to the default target.
- **Delivery.** A 5xx on the deferred-message path still tries the bot's own message for the thread;
  a 5xx while reopening an archived thread still posts to the parent channel.
- **Approval cards.** An unknown-pause card names the integration's slash command instead of Slack's
  "send another message". A card whose post failed removes only its own record (`deleteCard` bound to
  `plan.cardId()`), so a replacement card's buttons survive.
- **Ambiguous thread claim** reads the primary (`readUserConversationFromPrimary`) before ending the
  candidate conversation, so a lagging secondary cannot retire a conversation the mapping names.
- **Manager and operator.** The channel page picks Discord's (and the other types') settings from the
  lower-cased channel type, as the server matches it. The operator prompt names the configured
  `commandName`. The prompt changed, so the operator revision stays at 100 with a new fingerprint.
- **Docs.** `docs/metrics.md` and the dashboard descriptions list `start_thread`,
  `cluster_unavailable`, `busy`, `superseded` and `correction_failed`. `docs/discord.md` says what to
  check before enabling Discord on a deployment whose identity provider has `discord:` usernames
  (reserved namespace, no automatic migration).

### Decision

- No automatic migration for `discord:`-prefixed identity-provider accounts: ownership is the exact
  principal string, so any rename needs a per-account decision about its history.
