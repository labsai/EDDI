## Last fixes before 6.8.0: schedule warning, Updates link, base image (2026-12-30)

**Repo:** EDDI — **Branch:** `fix/release-6.8-last-checks`

Found while testing the 6.8.0 image on PostgreSQL:

- **False warning on every PostgreSQL restart.** The count of ownerless schedules left out only the alert and
  approval maintenance schedules, so the health rollup, document job sweeper, document library reaper and audit
  checkpoint schedules were reported as rows to "attribute or delete manually". All system markers are now in one
  list, `PostgresScheduleStore.SYSTEM_SCHEDULE_MARKERS`. Ownerless approval timeouts are still counted, as before.
- **Updates page for approvers.** The version in the Manager's sidebar no longer links to a page the role may not
  open (it opens the About dialog), and the Manager no longer asks for the update-check switch as a role the server
  refuses.
- **Base image.** `ubi10/openjdk-25-runtime:1.24` moves to digest `67e0383a…`, with security fixes in glibc, curl,
  dbus and Kerberos and a newer OpenSSL. Same OpenJDK 25.0.5.1.
- **`minimatch` 11.0.25** (GHSA-p9q2-3w37-w9wr), with the `brace-expansion` and `@isaacs/nonrecursive-glob-match`
  versions it needs. Development tools only, not part of the shipped UIs.
