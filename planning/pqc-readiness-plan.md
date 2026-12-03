# Post-Quantum and Classical-Weakness Readiness — Plan and Status

> **Status:** PQ-1 (inventory) and PQ-5a (versioned, verifiable agent signatures on audit entries) are **done**. All other steps are **open**. Re-prioritised on 2026-12-03 after the NSA advisory of 2026-12-01 (§1).
> **Written:** 2026-12-03, on `origin/main` @ `dfd53fcf0c`. Merged text has cited this file since 2026-10-15 ([`docs/changelog/2026-10.md`](../docs/changelog/2026-10.md), [`throughput-optimization-plan.md`](throughput-optimization-plan.md), [`http-client-consolidation-plan.md`](http-client-consolidation-plan.md)), but it was never committed. This version is rebuilt from those references, from the changelog and from the code. Three step ids appear in merged text and keep their meaning: **PQ-1**, **PQ-3** and **PQ-5a**. The other ids are assigned here.
> **Related:** [`docs/cryptography.md`](../docs/cryptography.md) (the inventory, enforced by `CryptoInventoryTest`), [`docs/agent-signing.md`](../docs/agent-signing.md), [`docs/audit-ledger.md`](../docs/audit-ledger.md), [`docs/security.md`](../docs/security.md#tls-requirements).
> Paths are relative to `src/main/java/ai/labs/eddi/` unless they start with `src/`, `docs/` or `planning/`.

---

## 1. Why this plan changed on 2026-12-03

[`docs/cryptography.md`](../docs/cryptography.md) was written against a **quantum** threat. That threat makes TLS urgent (harvest now, decrypt later) and signatures a medium-term concern. A new source now suggests a **classical** weakness as well. It comes in three layers, and they carry different weight:

| Layer | What it says | Weight for us |
|---|---|---|
| NSA Cybersecurity Advisory, 2026-12-01 ("Immediate Actions" toward PQC, written for National Security Systems) | Inventory key establishment, signatures and certificates. Flag what CNSA 1.0/2.0 does not approve, which includes curves other than P-384/P-521 and EdDSA. Use hybrid key exchange in TLS. Root PKI on RSA-3072 or P-384. Move to PQC now. | Official guidance, but NSS-scoped and terse |
| Joint ONCD/NSA/CISA statement, same day | Frontier AI companies disclosed cryptanalytic advances to the US government. The current assessment is that they are **not an immediate and widespread threat**. | Official. Bounds the urgency |
| Filippo Valsorda's reading ([words.filippo.io/nsa-advisory](https://words.filippo.io/nsa-advisory/), 2026-12-02) | P-256 and Curve25519/X25519/Ed25519 are probably weakened by a classical attack: the advisory excludes them by omission. RSA and P-384 are a stopgap. ML-KEM and ML-DSA hold up. His advice: X25519MLKEM768 for TLS now, ML-DSA for private PKI, be ready to rotate quickly. He announced a fuller guide. | Informed inference, **not confirmed**. Names RFC 10024 for hybrid TLS and OpenSSH 10.6 with `ssh-mldsa44-ed25519`; we have not verified either |

**What this changes for EDDI.** Ed25519 is the one public-key algorithm EDDI chooses for itself (agent identity, group-transcript signatures, agent signatures on audit entries). The inventory treats it as safe until a quantum computer arrives. If Filippo's reading holds, a well-resourced attacker may be able to forge it sooner. The audit ledger keeps those signatures for years, so that matters most there. The TLS story barely moves: it was already the urgent item, and the JDK still offers no hybrid group. What moves is that `x25519` and `secp256r1`, the groups JSSE prefers today, may no longer be good even as the classical half.

**What it does not change.** Everything symmetric — the vault, the vault checksums, the audit HMAC chain, cluster message signing, and the Slack, webhook and alert HMACs — is untouched (see the inventory). The ledger's HMAC canonical forms stay frozen.

**Policy for this plan.** Do the steps that pay off whether or not the classical attack is real, now. Hold the steps that only make sense if it is real (default flips, refusing Ed25519) behind the triggers in §5, and revisit when the promised follow-up guidance or a paper appears.

## 2. Where it stands

| Step | Scope | State |
|---|---|---|
| **PQ-1** | Cryptography inventory and threat model: [`docs/cryptography.md`](../docs/cryptography.md) plus `CryptoInventoryTest`, which fails on any JCA algorithm that is not listed, on unresolvable arguments, on a pinned provider, and on stale entries | **Done** (2026-10-15, `feat/pqc-crypto-inventory`) |
| **PQ-2** | Advisory response in the docs: threat model, operator guidance, no runtime change | **Open** — do first, §3.1 |
| **PQ-3** | TLS named groups: startup visibility, an operator knob, JDK tracking | **Open**, §3.2. A per-client `tls.named-groups` key was dropped in Phase 1 of the outbound HTTP work because `java.net.http.HttpClient` discards `namedGroups` |
| **PQ-4** | Minimum key strength for signatures a third party chooses (JWT assertions, S/MIME, DKIM, OIDC) | **Open**, §3.3 |
| **PQ-5a** | Agent signatures on audit entries are versioned (`v<keyVersion>:<signature>`), honour revocation, and are verified by `/auditstore/verify`; signing negative cache (= throughput WS8.1) | **Done** (2026-11-07 and 2026-11-08, see [`docs/changelog/2026-11.md`](../docs/changelog/2026-11.md)). Key provisioning, rotation and revocation landed alongside (#1365) |
| **PQ-5b–f** | Crypto-agile agent signing: algorithm on the key, ML-DSA keys, a downgrade-proof minimum-algorithm policy, a default flip | **Open** — the main code work, §3.4 |
| **PQ-6** | Audit checkpoints a third party can verify: a post-quantum signature over a Merkle root | **Open**, lower priority, §3.5 |
| **PQ-7** | Operations outside this repository | **Checklist**, §3.6 |

## 3. Steps

### 3.1 PQ-2 — Advisory response in the docs (days, no runtime change)

1. **Threat model.** Add a third row to the table in [`docs/cryptography.md`](../docs/cryptography.md): a possible *classical* weakness of 256-bit elliptic curves (P-256, X25519, Ed25519). Mark it **reported, not confirmed** and cite the three sources by name. Change "Medium term" for signature forgery to "medium term, possibly sooner", and qualify "Ed25519 stays the default" in the roadmap with a pointer to this plan.
2. **Inventory column.** Mark the rows that rest on P-256, X25519 or Ed25519 (agent signing, DKIM `ed25519-sha256`, S/MIME on a P-256 certificate, the default TLS groups, ES256 OIDC tokens) so that an operator sees the exposure in one place.
3. **Operator guidance**, in the same page and linked from [`docs/security.md`](../docs/security.md#tls-requirements):
   - Inbound: terminate TLS at a proxy or load balancer that offers `X25519MLKEM768`. This is already the recommendation; make it the first line rather than a fallback, and give a verification command (`openssl s_client -groups X25519MLKEM768` against the public endpoint).
   - Private PKI and certificates EDDI is given (S/MIME, NATS mutual TLS, `quarkus.http.ssl`): prefer RSA-3072 or P-384. Use ML-DSA where the consuming software supports it.
   - OIDC: the issuer chooses the token algorithm. For Keycloak, an RS256 realm key of at least 3072 bits, or ES384, rather than ES256.
   - Agent signing: until PQ-5 ships there is no alternative to Ed25519. Say so, and say that agents which sign should be ready to rotate.
4. **Platform Operator.** Its prompt (`ui/manager/src/lib/operator/system-prompt.ts`, the signing-keys paragraph) names no algorithm and says nothing about TLS groups, so PQ-2 leaves it alone. PQ-5c is the change an admin will ask the operator about ("can this agent use a post-quantum key?"), so the PQ-5 PR updates the prompt and bumps `operator-revision.json` (AGENTS.md §4.6).

### 3.2 PQ-3 — TLS key exchange

Fact, re-checked 2026-12-03 on JDK 25.0.1: JSSE supports and defaults to `x25519, secp256r1, secp384r1, secp521r1, x448, ffdhe2048…8192`. No hybrid group exists, so **no EDDI setting can enable post-quantum TLS from the JVM today.**

1. **Startup visibility** (the roadmap's item 4). At boot, log the default named groups and whether any hybrid group (name containing `MLKEM`) is present. Expose the same as a gauge (`eddi.tls.hybrid_kex.available`). That makes the JDK upgrade below observable in every deployment without anyone re-running a probe.
2. **Operator knob, global.** The JSSE system property `jdk.tls.namedGroups` should reach every client that leaves the groups at the JDK default: `java.net.http.HttpClient`, the MongoDB, PostgreSQL and NATS drivers, and Vert.x on the JDK engine. *Unverified per client:* confirm with a handshake capture for each before documenting it. Document it with two profiles: the default, and a **strict** list (`secp384r1,secp521r1,ffdhe3072,ffdhe4096`, adding the hybrid group once the JDK has one). Strict means "no 256-bit curves", the CNSA reading. Before recommending the strict list, verify that each endpoint class still connects: the main LLM providers, Atlas, managed PostgreSQL, NATS. Some providers' edges may not offer P-384. Record the results in the docs. Pass it through `JAVA_OPTS_APPEND` in the image and as a Helm value. A Helm change is a chart version bump (AGENTS.md §1).
3. **Per-client groups.** Leave per-client named groups alone unless an operator needs them. The global property covers the need, and the per-client routes (an `SSLContext` wrapper, or the Vert.x engine — unverified, see [`http-client-consolidation-plan.md`](http-client-consolidation-plan.md) Phase 4 item 5) cost more than they are worth today.
4. **JDK tracking.** Watch for the first JDK whose JSSE ships `X25519MLKEM768`, and check its release notes to see whether it is on by default. When one ships, decide whether to move the base image to it: a non-LTS JDK in production is a real trade-off, while a backport to the 25 LTS line would be free. Re-run the probe in [`docs/cryptography.md`](../docs/cryptography.md#tls-key-exchange) before claiming anything. Outbound connections pick the group up with no code change.

### 3.3 PQ-4 — Minimum strength where a third party chooses the algorithm

EDDI cannot replace these algorithms. It can only refuse, or warn about, weak keys. Every new floor must be **configurable**, with the current behaviour as the default, because refusing breaks a working integration.

| Where | Today | Proposed |
|---|---|---|
| `connections/oauth/SigningKey` (RS256 JWT assertions, `private_key_jwt`) | RSA ≥ 2048 | Warn below 3072 in the connection validator. A config `eddi.connections.jwt.min-rsa-bits` (default 2048) for operators who want to refuse. RS256 stays the only algorithm, because the token endpoint dictates it |
| `engine/mail/SmimeSigner` and `SmimeCertificateCheck` | RSA, or EC on any curve | The certificate check reports the curve or size. Warn on P-256 and RSA < 3072. An `emailControl.smime` minimum (default: accept everything accepted today) |
| `engine/mail/DkimVerifier` | `rsa-sha256` ≥ 1024 bits, `ed25519-sha256` | Verification only, and the sender chooses. Record the algorithm and key size in the verification result and in metrics. Add no refusal: it would drop legitimate mail. Revisit if the attack is confirmed (§5) |
| OIDC token verification (`quarkus-oidc`) | Whatever the issuer signs with | Docs only (PQ-2). Optionally a startup warning when the JWKS holds only P-256 or RSA-2048 keys |

### 3.4 PQ-5 — Crypto-agile agent signing

**Today.** `configs/agents/AgentSigningService` hard-codes `Ed25519` (`ALGORITHM`, `isEd25519PublicKey`). `configs/agents/rest/RestAgentStore` refuses any key that is not Ed25519. `AgentPublicKey(version, publicKeyB64, validFromMs, validUntilMs, revoked)` has **no algorithm field**. Signatures bind a `keyVersion`: `SignedEnvelope.keyVersion`, and `v<keyVersion>:` on audit entries. Signing is opt-in per agent (`security.signInterAgentMessages`), and so is verification (`security.requirePeerVerification`, `engine/internal/groups/GroupSigningGuard`).

**The design rests on one observation.** Every signature already names its key version, and a key version is one key. If the key carries its algorithm, neither the envelope nor the audit format has to change. The verifier looks up the key and verifies with that key's algorithm. Old data keeps verifying exactly as before.

- **PQ-5b — Algorithm on the key.** Add `algorithm` to `AgentPublicKey`: `Ed25519`, `ML-DSA-65` or `ML-DSA-87`. Absent means `Ed25519`, so every stored agent and every old ZIP import reads as before (AGENTS.md §1: stored JSON is the only compatibility concern). The validator in `RestAgentStore` checks the key against its declared algorithm. The public half is still a Base64 X.509 SubjectPublicKeyInfo, which the JDK encodes for ML-DSA too. Add the `KeyPairGenerator`, `KeyFactory` and `Signature` entries for `ML-DSA-*` to `CryptoInventoryTest.ALLOWED` and to the inventory in the same change.
- **PQ-5c — ML-DSA keys.** `POST /agentstore/agents/{id}/signing-keys` takes an optional `algorithm`. A key generated as ML-DSA follows the same vault path (`SecretReference` reserved prefix) and the same rotation and revocation. **Size check first:** an ML-DSA-65 signature is 3,309 bytes against Ed25519's 64, and the public key is 1,974 bytes against 32. Measure the effect on group-transcript documents and audit entries per turn before shipping. Conversation memory is loaded on every turn (AGENTS.md §4.7). Expose the algorithm in the Manager's key panel and through MCP. Check the skills in `integrations/claude-plugin/` (AGENTS.md §4.6 item 5).
- **PQ-5d — Hybrid or pure.** *Decision needed.* A pure ML-DSA-65 key is native to the JDK and simple. A hybrid (Ed25519 and ML-DSA-65, both must verify) also survives a break of ML-DSA, but it needs a composite encoding of our own until the IETF composite-signature work settles. **Recommendation:** pure ML-DSA first. Revisit hybrid only if the IETF format is final by the time PQ-5c lands.
- **PQ-5e — Minimum-algorithm policy, against downgrade.** A verifier needs a floor, `security.minimumSignatureAlgorithm`. With the floor at ML-DSA, an entry signed by an Ed25519 key is treated as unverified, even when that key version is still valid. Without a floor, an attacker who can forge Ed25519 forges under the agent's old key version. Revocation also covers this, so the rotation guide must say: generate the ML-DSA key, then **revoke** the Ed25519 versions. `/auditstore/verify` should report the algorithm of each agent signature, so an auditor can tell old evidence from new.
- **PQ-5f — Default flip.** Make ML-DSA-65 the default for *new* keys. Hold this behind §5, or ship it with a release once PQ-5b–e have run in a deployment. Existing keys are never rotated automatically: rotation is an admin action, and a key change mid-conversation must not leave a group transcript unverifiable.
- **Peers outside EDDI.** A search of `src/main/java` on 2026-12-03 found no A2A or agent-card code that publishes `AgentPublicKey`, so today only EDDI verifies these signatures. If a key is ever published to external verifiers, the algorithm field becomes protocol-visible and needs a note in [`docs/a2a-protocol.md`](../docs/a2a-protocol.md).

### 3.5 PQ-6 — Third-party-verifiable audit checkpoints

This is the roadmap's item 3. An optional periodic checkpoint signs a Merkle root, over publicly recomputable digests of the entries, with an ML-DSA key whose public half is pinned out of band. An auditor can then verify offline, which the symmetric HMAC does not allow. It depends on PQ-5c (ML-DSA keys in the vault). Background work runs on `ScheduleFireExecutor` (AGENTS.md §4.2). The advisory does not raise its priority: the HMAC chain it complements is unaffected.

### 3.6 PQ-7 — Operations, outside this repository

Not tracked by any test. This is a checklist for the people who run deployments:

- Staging and customer ingress: offer `X25519MLKEM768`, then verify with `openssl s_client`.
- Keycloak realms: signing keys RSA ≥ 3072 or ES384. Rotate realm keys that are ES256.
- SSH and other team keys: follow the post's OpenSSH advice once it is verified.
- Inventory of agents that sign (`security.signInterAgentMessages=true`) per deployment, so PQ-5 rotation knows its scope.

## 4. Order

1. **PQ-2** (docs). Small, and it is what operators need this week.
2. **PQ-3.1–3.2** (startup visibility and the documented strict named-groups profile, after the endpoint compatibility check).
3. **PQ-5b, 5c, 5e** together, in one PR: the algorithm tag without ML-DSA keys is dead weight, and ML-DSA keys without a floor do not protect against downgrade.
4. **PQ-4** (warnings and configurable floors).
5. **PQ-5f** and **PQ-3.4**, when §5 or the JDK says so.
6. **PQ-6**.

## 5. Triggers that pull steps forward

| If | Then |
|---|---|
| A practical classical attack on Ed25519 is published or confirmed | Ship PQ-5f immediately. Report Ed25519 agent signatures in `/auditstore/verify` as "legacy algorithm" rather than "verified". Tell operators to rotate and revoke |
| Same for P-256 or X25519 | Make the strict `jdk.tls.namedGroups` profile the image default (after the §3.2 compatibility check). Consider refusing P-256 S/MIME certificates and `ed25519-sha256` DKIM signatures by default |
| A JDK (LTS or backport) ships `X25519MLKEM768` in JSSE | PQ-3.4: move the base image, re-run the probe, update the inventory |
| Follow-up guidance (NSA, CISA, or the announced follow-up post) changes the picture | Re-read §1 and re-order §4 |

## 6. Open decisions

1. **PQ-5d:** pure ML-DSA-65, or a hybrid with Ed25519? (Recommendation: pure first.)
2. **ML-DSA-65 or ML-DSA-87** as the default for new keys? CNSA 2.0 asks for 87. 65 is half the size, at NIST category 3.
3. **Strict TLS profile:** documented opt-in, or the image default? It depends on the endpoint compatibility results and on §5.
4. **Non-LTS JDK** in the production image if it is the only way to hybrid TLS from the JVM?
