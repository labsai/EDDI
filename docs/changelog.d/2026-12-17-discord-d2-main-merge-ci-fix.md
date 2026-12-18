## Discord PR: merge with main, CI compile fix (2026-12-17)

Branch `feat/discord-d2`. Merged `origin/main` into the branch and fixed what the merge and the last CI run broke.

- `SlackInteractivityHandler` did not compile (missing `SlackApprovalRecord` import and a `card` variable that the shared `ChatHitlNotices.checkCard` path no longer exposes). The handler now collects the records its lookup read and picks the matched card after `checkCard` accepted, so the resolved-card finalisation from `main` keeps working.
- The Discord dashboard panels (ids 490, 491) collided with `main`'s RAG ingestion panels; they are now 492 and 493 in `docs/monitoring/eddi-full-metrics-dashboard.json`, and the Kubernetes dashboard parts were regenerated with `scripts/sync-monitoring-assets.py`.
- Operator revision bumped to 128 on top of `main`'s 127 (the merged prompt differs from `main`'s); fingerprint refreshed.
