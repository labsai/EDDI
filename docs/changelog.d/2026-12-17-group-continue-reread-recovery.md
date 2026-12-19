## Discord PR: a failed continuation re-read no longer strands a discussion (2026-12-17)

Branch `feat/discord-d2`. `GroupLifecycleOps.continueDiscussion` re-reads the discussion after its `COMPLETED` to `IN_PROGRESS` compare-and-set. If that read threw, the stored state stayed `IN_PROGRESS` with no leg running, and every retry was refused until startup crash recovery. A failed re-read now hands the discussion back as `COMPLETED` (nothing has changed yet) and rethrows. Also made the Discord late-failure test wait for its metric as well as the notice.

## Discord: an imported binding's public key is proven before it verifies anything (2026-12-17)

Branch `feat/discord-d2`. The save-time application proof ties a Discord integration's `publicKey` to its application, but an import or direct store write skips it, so an unproven key could have become the key that signs interactions and their user identities. A passed save now stores a server-written `keyProof` on the integration; `ChannelConnectionCredentials.applicationProven` accepts a binding whose stored proof matches its configuration with no call to Discord, refuses one without a proof at once and proves it in the background (deduplicated, bounded, 30-second negative cache), so the request path never waits on Discord. And `RestDiscordWebhook` only counts keys of proven bindings. An unproven binding is refused with 401 (`key_not_proven`) until the proof passes or it is saved. Documented in `docs/discord.md`. Tests: `ChannelConnectionCredentialsTest`, `RestDiscordWebhookTest`.

## Discord: the saved key proof survives the router copy and cannot be imported (2026-12-17)

Branch `feat/discord-d2`. `ChannelTargetRouter` copied integrations without their `keyProof`, so a saved binding was re-proven after every restart; the copy now keeps it. ZIP import now clears `keyProof` (`RestImportService.dropServerRecordedFields`), because its digest is unkeyed and an editor could otherwise import a forged one. Two wording fixes in `docs/discord.md`.
