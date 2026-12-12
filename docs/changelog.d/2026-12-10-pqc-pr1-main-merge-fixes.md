## PQC part 1: main merge fixes (2026-12-10)

Repo: EDDI, branch `feat/pqc-tls-floors-checkpoints`.

Merged `origin/main` (attachments quota reservations, email approval gate) and fixed what the combination broke:

- `RestAuditCheckpoints` carries `@PlatformPlane`: the signed ledger spans every org, and `OrgEntryPointBindingTest` requires every REST resource to declare its plane.
- `quarkus.micrometer.binder.http-server.max-uri-tags` goes from 500 to 700: the API passed 400 paths, and `HttpMetricsUriTagsConfigTest` keeps 100 tags of headroom.
- `StoreParameterChecks.EDDI_TABLES` lists both the checkpoint tables and main's `attachment_reservations`.
- Helm chart 2.15.0 -> 2.16.0: main's own 2.15.0 (#1400) took the number the `jvm.extraJdkJavaOptions` change had; `EXPECTED_CHART_VERSION` follows.
- Operator: the audit-checkpoint line is dropped from the prompt (main has no headroom under its cost budget; the operator reads the `audit-ledger` docs page on demand), so the prompt equals main's; the allow-list change keeps revision 104 (main is 103), the lineage covers through 103, and the fingerprint is refreshed from CI.
- Monitoring: the three-part full-metrics dashboard split still passes `scripts/sync-monitoring-assets.py --check`.
