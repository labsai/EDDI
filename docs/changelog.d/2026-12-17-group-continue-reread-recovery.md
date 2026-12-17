## Discord PR: a failed continuation re-read no longer strands a discussion (2026-12-17)

Branch `feat/discord-d2`. `GroupLifecycleOps.continueDiscussion` re-reads the discussion after its `COMPLETED` to `IN_PROGRESS` compare-and-set. If that read threw, the stored state stayed `IN_PROGRESS` with no leg running, and every retry was refused until startup crash recovery. A failed re-read now hands the discussion back as `COMPLETED` (nothing has changed yet) and rethrows. Also made the Discord late-failure test wait for its metric as well as the notice.

## Discord: an imported binding's public key is proven before it verifies anything (2026-12-17)

Branch `feat/discord-d2`. The save-time application proof ties a Discord integration's `publicKey` to its application, but an import or direct store write skips it, so an unproven key could have become the key that signs interactions and their user identities. `ChannelConnectionCredentials.applicationProven` now runs the proof at intake (cached: one hour for a pass and 30 seconds for a failure; a passed save seeds it), and `RestDiscordWebhook` only counts keys of proven bindings. An unproven binding is refused with 401 (`key_not_proven`) until the proof passes or it is saved. Documented in `docs/discord.md`. Tests: `ChannelConnectionCredentialsTest`, `RestDiscordWebhookTest`.
