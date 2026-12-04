## docs(planning): post-quantum readiness plan, re-prioritised for the 2026-12-01 NSA advisory (2026-12-03)

**Repo / branch:** EDDI, `docs/post-quantum-crypto-plan`

**What changed:** merged text has cited `planning/pqc-readiness-plan.md` since the cryptography inventory landed (PQ-1, 2026-10-15), but the file was never committed. [`planning/pqc-readiness-plan.md`](../../planning/pqc-readiness-plan.md) now exists. It is rebuilt from the changelog and the code, and keeps the three step ids already cited (PQ-1, PQ-3, PQ-5a). It records PQ-1 and PQ-5a as done and lays out the open steps:

- PQ-2: the advisory response in [`docs/cryptography.md`](../cryptography.md).
- PQ-3: TLS — startup visibility, a strict `jdk.tls.namedGroups` profile passed through `JDK_JAVA_OPTIONS`, a TLS 1.3-only option, the in-repo nginx config, an image test that keeps the hybrid group `X25519MLKEM768` in the defaults, and what EDDI cannot fix (peer certificates).
- PQ-4a: network-reachable signatures first — an OIDC token algorithm allow-list and DKIM algorithm visibility. PQ-4b: key-strength floors for JWT assertions and S/MIME (SHA-384 with P-384).
- PQ-5b–g: crypto-agile agent signing with ML-DSA keys, a new *superseded* key state, and a minimum-algorithm floor read from the agent's newest version.
- PQ-6: post-quantum audit checkpoints, with a minimal version ahead of the PQ-5 PR.
- PQ-7: an operations checklist.

`AGENTS.md` §3 lists the plan, and [`planning/throughput-optimization-plan.md`](../../planning/throughput-optimization-plan.md) now links it.

**Why now:** the NSA advisory of 2026-12-01 asks for an immediate move to post-quantum cryptography and leaves P-256 and EdDSA out of its approved list. Filippo Valsorda reads that as a likely classical weakness of P-256, X25519 and Ed25519. A joint ONCD/NSA/CISA statement calls the underlying advances "not an immediate and widespread threat". The plan separates these three sources and treats the classical weakness as reported, not confirmed.

**Design decisions:**

- Steps that pay off either way come first: docs, TLS visibility, algorithm-tagged keys.
- Default flips wait behind explicit triggers (plan §5).
- Agent-signing agility needs no envelope or audit-format change. Signatures already name a key version, so the algorithm goes on the key, and a missing algorithm means Ed25519 for stored data.
- **The production image already does post-quantum TLS key exchange.** A probe inside the pinned `ubi10/openjdk-25-runtime:1.24` image (Red Hat OpenJDK 25.0.5.1) found `X25519MLKEM768` first in JSSE's default named groups, a backport of JEP 527, which upstream shipped in JDK 27. Outbound handshakes from the image to the OpenAI, Anthropic and Google LLM APIs ran TLS 1.3 with that group. An Oracle JDK 25.0.1 has no hybrid group, so the statement in [`docs/cryptography.md`](../cryptography.md#tls-key-exchange) holds for some JDK 25 builds but not for the image; PQ-2 corrects it. Red Hat publishes no JDK 27 UBI image, and no JDK move is needed. `ML-DSA` and `ML-KEM` were confirmed in the JCA on JDK 25.0.1.
- Revised after a critical review. Migrating an agent must not revoke its Ed25519 keys: revocation in `GroupSigningGuard` and `AuditAgentSigner` is retroactive, so it would invalidate every signature the key ever made. A *superseded* state retires a key while keeping its past signatures readable as "legacy algorithm".
- The floor is read from the agent's newest version and a deployment setting, never from the version a signature names: an audit entry's `agentVersion` is chosen by its writer.
- Rotation gives the previous key an expiry, which `createCurrent` does not do today. A post-quantum checkpoint made before a break is the only proof that an Ed25519 signature predates it, so PQ-6 moves up.

**Next:** PQ-2. The open decisions (pure ML-DSA or a hybrid, ML-DSA-65 or ML-DSA-87, how an erasure treats a superseded key's signature, strict TLS as an opt-in or the default, whether checkpoint roots must leave the deployment) are in plan §6.
