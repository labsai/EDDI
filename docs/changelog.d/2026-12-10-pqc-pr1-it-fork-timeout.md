## Integration tests: fork timeout raised to 20 minutes (2026-12-10)

Repo: EDDI, branch `feat/pqc-tls-floors-checkpoints`.

The `Integration Tests` job failed with "There was a timeout in the fork" although all 1427 tests that ran passed: the fork was killed at its 15-minute cap while running the last IT. The suite had grown past the cap with the two audit checkpoint ITs (about 145 s together) and `ImageTlsGroupsIT`. `forkedProcessTimeoutInSeconds` in `pom.xml` goes from 900 to 1200; the cap is still a guard against a hung container start, not a budget.

Also merged `origin/main` (operator revision 103, lineage union, re-synced the Kubernetes dashboard copies, and the audit checkpoint heartbeat re-arm now throws a store failure like the HITL one so the retrying caller sees it).
