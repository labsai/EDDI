## Agent Health H5: merged the squash-merged H4 and main (2026-12-10)

Repo and branch: EDDI, `feat/agent-health-h5`.

H4 was squash-merged into `main`, so this branch took H4's final head first and then `main`. H4's review fixes (report-link live check, profile store locks, permanent-delete fence, `HealthAlertEvaluator` transition identity, first sight per day, stale state and Apdex threshold skip, the `AlertEngine.fireHealth` overload, the rollup's fire-timeout bound, the outcome store's revision guard) are kept as merged; H5's business join is layered on top.

Where both sides touched the same code: the outcome store's schema step also adds the H5 `refs` column and index, the orphan sweep also deletes a conversation's business events, the report adds the business section before the public-sections filter, and `StoreParameterChecks` lists `health_events`. Operator revision bumped to 103 (the health prompt names the business events and the export), lineage is the union of both sides.

CI follow-up: `health_events` wrapped for the formatter; the Operator prompt trimmed under its size budget (health and alert sections condensed, detail stays on the docs pages) and the revision bumped to 104 (fingerprint refreshed from CI). `McpToolContractTest` count stays 131: the tool count is unchanged against main.
