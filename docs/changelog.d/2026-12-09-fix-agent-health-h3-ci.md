## Agent Health H3: CI fixes after the main merge (2026-12-09)

Repo and branch: EDDI, `feat/agent-health-h3`.

- `RestImportService` imports the archive's connections in file-name order instead of the filesystem's directory order, so which connections exist when a later one fails is reproducible; `RestImportServiceConnectionsTest.upgradeConnectionPhaseFailureRollsBackTheFirstConnection` depended on the listing order and failed on the CI runner.
- `ScheduleFireExecutorTest` uses imports for `HealthRollupService` and `HealthSchedules` instead of inline fully-qualified names (`ImportStyleTest`, AGENTS.md 4.7).
