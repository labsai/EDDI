## 🔐 feat(tls): hybrid post-quantum TLS made visible, configurable and pinned; advisory response in the crypto docs (PQ-2, PQ-3) (2026-12-05)

**Repo:** EDDI (`feat/pqc-tls-docs`)

### What changed and why

The NSA advisory of 2026-12-01 and the reading of it that followed raised the possibility of a *classical* weakness of 256-bit curves (P-256, X25519, Ed25519). At the same time a probe showed that [`cryptography.md`](../cryptography.md#tls-key-exchange) was wrong about TLS: the production image's Red Hat OpenJDK 25.0.5.1 already offers the hybrid group `X25519MLKEM768` first, and the LLM providers choose it. This entry corrects the docs and makes the hybrid group visible, tunable and hard to lose.

- **Docs (PQ-2).** [`cryptography.md`](../cryptography.md): a third threat-model row for the reported, unconfirmed classical weakness, with its three sources; signature forgery is now "medium term, possibly sooner". The TLS section is rewritten from probes run on 2026-12-04/05: default named groups per JDK (the image and Temurin 25.0.5.1 have `X25519MLKEM768`; Temurin 25.0.4.1 — the `mise.toml` pin —, Temurin 25.0.1 and Oracle 25.0.1 do not), the server's choice read from JSSE handshake logs for `HttpClient` (OpenAI, Anthropic, Google, Mistral), `SSLSocket` (Gmail IMAP/SMTP; Office 365 IMAP has no hybrid group) and the HTTP server under `quarkus.http.ssl*` (checked with `openssl s_client` against the 6.7.1 image). The MongoDB, PostgreSQL and NATS drivers and the Vert.x client are marked not verified. New: an exposure table for the rows resting on P-256/X25519/Ed25519, an "Operator guidance" section (linked from [`security.md`](../security.md#tls-requirements)) that puts post-quantum TLS at the proxy first, gives a verified `openssl s_client -groups X25519MLKEM768` check, recommends RSA-3072/P-384 certificates and RS256 ≥ 3072 or ES384 OIDC keys, and tells operators to **supersede**, not revoke, Ed25519 agent keys when post-quantum keys arrive. Roadmap items 2 and 3 reworded (legacy reporting on the audit path rather than rejection; checkpoints as the evidence-preserving step), item 4 marked done. Certificates are stated to be outside EDDI's control.
- **Startup visibility (PQ-3.1).** `engine/net/TlsKeyExchangeReport` logs the effective named groups and protocols once at boot, WARNs when no group containing `MLKEM` is offered, and exports `eddi_tls_hybrid_kex_available` (1/0). Charted on the Full Metrics Reference dashboard (Outbound HTTP row) and described in [`metrics.md`](../metrics.md).
- **Operator knob (PQ-3.2).** `jdk.tls.namedGroups` through `JDK_JAVA_OPTIONS`, with the full value including the image's flags; a default and a strict profile (`X25519MLKEM768,SecP384r1MLKEM1024,secp384r1,secp521r1,ffdhe3072,ffdhe4096`, checked to be accepted by the image's JSSE and to connect to the providers above); the trap that a JDK silently drops names it does not know (Oracle 25.0.1 reduces the strict list to `secp384r1`). Helm: `eddi.jvm.extraJdkJavaOptions` (default empty, nothing rendered) restates the image's flags and appends the value; `DeploymentManifestsTest` keeps the restated flags equal to the Dockerfile's. Chart 2.14.4 → 2.15.0.
- **TLS 1.3 only (PQ-3.3).** `eddi.email.tls13-only` (default `false`) restricts `SafeSocketConnector` — `startTls` and the Angus Mail properties — to TLS 1.3. Outbound JDK clients use `-Djdk.tls.client.protocols=TLSv1.3` (verified for `HttpClient`).
- **In-repo ingress (PQ-3.4).** `gcp/provision-vm.sh` gets `ssl_ecdh_curve X25519MLKEM768:X25519:secp384r1` as a commented, explained option: its `ubuntu-2204-lts` image installs OpenSSL 3.0.2, and `nginx -t` rejects the group there (also on 24.04, OpenSSL 3.0.13); Ubuntu 26.04's OpenSSL 3.5.5 accepts it.
- **Pinned in the image (PQ-3.6).** `ImageTlsGroupsIT` boots the production image and fails if its default named groups stop starting with `X25519MLKEM768` or the gauge is not 1.

### Design decisions

- No new inventory column: the exposure marker is a separate table, so parallel PQ work adding inventory rows does not conflict with it.
- The gauge says *offered*, not *negotiated*; per-handshake groups are only visible in JSSE debug output.
- The Platform Operator prompt is unchanged: an admin's TLS question is answered by the startup log, the metric and the docs page it already reads.

### What's next

Per-driver handshake checks (MongoDB Atlas, managed PostgreSQL, NATS) before the strict profile is recommended for them; consider moving the `mise.toml` Temurin pin to 25.0.5.1 so local runs offer the hybrid group too.

**Files:** [`TlsKeyExchangeReport.java`](../../src/main/java/ai/labs/eddi/engine/net/TlsKeyExchangeReport.java), [`SafeSocketConnector.java`](../../src/main/java/ai/labs/eddi/engine/net/SafeSocketConnector.java), [`ImageTlsGroupsIT.java`](../../src/test/java/ai/labs/eddi/integration/ImageTlsGroupsIT.java), [`cryptography.md`](../cryptography.md), [`security.md`](../security.md), [`configuration-reference.md`](../configuration-reference.md), [`metrics.md`](../metrics.md), `helm/eddi/`, `gcp/provision-vm.sh`

```decision-log
| 2026-12-05 | Hybrid TLS key exchange stays the JDK default, made visible (startup log, gauge) and pinned by an image IT; the strict named-group profile is a documented opt-in | The production image's JDK already offers X25519MLKEM768; the risk is losing it silently, not lacking it | A per-client named-groups setting (dropped in the outbound HTTP work, `planning/http-client-consolidation-plan.md`); making the strict profile the image default before the database and NATS endpoints are checked |
```
