## Discord PR: a failed continuation re-read no longer strands a discussion (2026-12-17)

Branch `feat/discord-d2`. `GroupLifecycleOps.continueDiscussion` re-reads the discussion after its `COMPLETED` to `IN_PROGRESS` compare-and-set. If that read threw, the stored state stayed `IN_PROGRESS` with no leg running, and every retry was refused until startup crash recovery. A failed re-read now hands the discussion back as `COMPLETED` (nothing has changed yet) and rethrows. Also made the Discord late-failure test wait for its metric as well as the notice.
