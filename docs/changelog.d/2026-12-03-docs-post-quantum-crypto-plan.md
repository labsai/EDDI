## docs(planning): post-quantum readiness plan, re-prioritised for the 2026-12-01 NSA advisory (2026-12-03)

**Repo / branch:** EDDI, `docs/post-quantum-crypto-plan`

**What changed:** merged text has cited `planning/pqc-readiness-plan.md` since the cryptography inventory landed (PQ-1, 2026-10-15), but the file was never committed. [`planning/pqc-readiness-plan.md`](../../planning/pqc-readiness-plan.md) now exists. It is rebuilt from the changelog and the code, and keeps the three step ids already cited (PQ-1, PQ-3, PQ-5a). It records PQ-1 and PQ-5a as done and lays out the open steps:

- PQ-2: the advisory response in [`docs/cryptography.md`](../cryptography.md).
- PQ-3: TLS named groups — startup visibility, a documented strict `jdk.tls.namedGroups` profile, and tracking a JDK with `X25519MLKEM768`.
- PQ-4: configurable key-strength floors where a third party chooses the algorithm.
- PQ-5b–f: crypto-agile agent signing with ML-DSA keys and a downgrade-proof minimum-algorithm policy.
- PQ-6: post-quantum audit checkpoints.
- PQ-7: an operations checklist.

`AGENTS.md` §3 lists the plan, and [`planning/throughput-optimization-plan.md`](../../planning/throughput-optimization-plan.md) now links it.

**Why now:** the NSA advisory of 2026-12-01 asks for an immediate move to post-quantum cryptography and leaves P-256 and EdDSA out of its approved list. Filippo Valsorda reads that as a likely classical weakness of P-256, X25519 and Ed25519. A joint ONCD/NSA/CISA statement calls the underlying advances "not an immediate and widespread threat". The plan separates these three sources and treats the classical weakness as reported, not confirmed.

**Design decisions:**

- Steps that pay off either way come first: docs, TLS visibility, algorithm-tagged keys.
- Default flips wait behind explicit triggers (plan §5).
- Agent-signing agility needs no envelope or audit-format change. Signatures already name a key version, so the algorithm goes on the key, and a missing algorithm means Ed25519 for stored data.
- Re-verified on JDK 25.0.1: JSSE still offers no hybrid group, while `ML-DSA` and `ML-KEM` are available through the JCA.

**Next:** PQ-2. The open decisions (pure ML-DSA or a hybrid, ML-DSA-65 or ML-DSA-87, strict TLS as an opt-in or the default, a non-LTS JDK) are in plan §6.
