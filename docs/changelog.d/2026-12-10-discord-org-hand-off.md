## Discord: carry the org binding into async work (2026-12-10)

Repo: EDDI, branch `feat/discord-d2`.

`OrgHandOffGuardTest` (main) failed on the merged ref because four Discord classes hand work to a virtual-thread executor without the org binding. `DiscordAppEventHandler`, `DiscordInteractionHandler`, `DiscordHitlSupport` and `DiscordGroupThreads` now wrap the submitted work with `OrgPropagation.wrap`, as the chokepoints on main do. They are not added to `NOT_YET_PROPAGATING`. `DiscordAppEventHandlerTest` proves the submitter's org is bound inside the worker.
