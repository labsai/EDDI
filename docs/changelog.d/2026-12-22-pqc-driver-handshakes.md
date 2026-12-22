## Hybrid TLS verified for the database, NATS and Vert.x clients (2026-12-22)

**Repo:** labsai/EDDI · **Branch:** `docs/pqc-driver-handshakes`

Closes the last open item of PQ-3 in [the post-quantum plan](../../planning/pqc-readiness-plan.md). Documentation only, no runtime change.

- **What was tested:** TLS handshakes of the MongoDB (sync and reactive), PostgreSQL, NATS and Vert.x clients, run on the production image's JDK with the driver versions EDDI ships, with the default groups and with the strict `jdk.tls.namedGroups` profile.
- **Result:** every client offers `X25519MLKEM768` first and follows `jdk.tls.namedGroups`. The server decides what is used: PostgreSQL 18 needs `ssl_groups` set, NATS needs 2.12, and the `mongo:7` image has no hybrid group.
- **Found:** the strict profile cannot connect to a PostgreSQL server that keeps its default `ssl_groups`. [`docs/cryptography.md`](../cryptography.md#tls-key-exchange) now says so where the profile is described.
- **Plan status corrected:** the checkpoint publication and the ML-DSA agent keys are on `main`, no longer on feature branches.
- **Not tested:** managed databases (Atlas, RDS and similar).
