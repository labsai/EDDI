# Post-Quantum and Classical-Weakness Readiness — Plan and Status

> **Status:** PQ-1, PQ-2, PQ-3 (except driver verification), PQ-4a, PQ-4b, PQ-5a and a minimal PQ-6 are **done** (2026-12-06). PQ-5b–e (crypto-agile agent signing) are **done** (2026-12-05, `feat/pqc-readiness`). Open: PQ-5f (hybrid, not wanted), PQ-5g (default flip, behind the §5 triggers), and PQ-7. The rest of PQ-6 (publishing roots, an offline verifier) is implemented on `feat/pqc-checkpoint-publication` (2026-12-07, §3.5). Re-prioritised on 2026-12-03 after the NSA advisory of 2026-12-01 (§1), and revised on 2026-12-04 after a critical review (key supersession instead of revocation, where the minimum-algorithm floor is read, checkpoints earlier, TLS authentication, externally reachable signatures first). The same day, a probe found that the production image's JDK already offers hybrid post-quantum TLS key exchange (§3.2), which retires the JDK 27 question.
> **Written:** 2026-12-03, on `origin/main` @ `dfd53fcf0c`. Merged text has cited this file since 2026-10-15 ([`docs/changelog/2026-10.md`](../docs/changelog/2026-10.md), [`throughput-optimization-plan.md`](throughput-optimization-plan.md), [`http-client-consolidation-plan.md`](http-client-consolidation-plan.md)), but it was never committed. This version is rebuilt from those references, from the changelog and from the code. Three step ids appear in merged text and keep their meaning: **PQ-1**, **PQ-3** and **PQ-5a**. The other ids are assigned here. "PQ-5a step 7", cited by the throughput plan and the 2026-10 changelog, is the signing negative cache; the original step list is lost, so no other step numbers below PQ-5a are defined.
> **Related:** [`docs/cryptography.md`](../docs/cryptography.md) (the inventory, enforced by `CryptoInventoryTest`), [`docs/agent-signing.md`](../docs/agent-signing.md), [`docs/audit-ledger.md`](../docs/audit-ledger.md), [`docs/security.md`](../docs/security.md#tls-requirements).
> Paths are relative to `src/main/java/ai/labs/eddi/` unless they start with `src/`, `docs/`, `planning/`, `helm/` or `gcp/`.

---

## 1. Why this plan changed on 2026-12-03

[`docs/cryptography.md`](../docs/cryptography.md) was written against a **quantum** threat. That threat makes TLS urgent (harvest now, decrypt later) and signatures a medium-term concern. A new source now suggests a **classical** weakness as well. It comes in three layers, and they carry different weight:

| Layer | What it says | Weight for us |
|---|---|---|
| NSA Cybersecurity Advisory, 2026-12-01 ("Immediate Actions" toward PQC, written for National Security Systems) | Inventory key establishment, signatures and certificates. Flag what CNSA 1.0/2.0 does not approve, which includes curves other than P-384/P-521 and EdDSA. Use hybrid key exchange in TLS. Root PKI on RSA-3072 or P-384. Move to PQC now. | Official guidance, but NSS-scoped and terse |
| Joint ONCD/NSA/CISA statement, same day | Frontier AI companies disclosed cryptanalytic advances to the US government. The current assessment is that they are **not an immediate and widespread threat**. | Official. Bounds the urgency |
| Filippo Valsorda's reading ([words.filippo.io/nsa-advisory](https://words.filippo.io/nsa-advisory/), 2026-12-02) | P-256 and Curve25519/X25519/Ed25519 are probably weakened by a classical attack: the advisory excludes them by omission. RSA and P-384 are a stopgap. ML-KEM and ML-DSA hold up. His advice: X25519MLKEM768 for TLS now, ML-DSA for private PKI, be ready to rotate quickly. He announced a fuller guide. | Informed inference, **not confirmed**. It also names an RFC number for hybrid TLS and an OpenSSH release with ML-DSA host keys; neither is verified, so neither goes into operator-facing docs until it is |

**What this changes for EDDI.** Ed25519 is the one public-key algorithm EDDI chooses for itself (agent identity, group-transcript signatures, agent signatures on audit entries). The inventory treats it as safe until a quantum computer arrives. If Filippo's reading holds, a well-resourced attacker may be able to forge it sooner. The audit ledger keeps those signatures for years, so that matters most there.

For TLS, the news is better than the inventory says. The production image's JDK (Red Hat OpenJDK 25.0.5.1) already offers the hybrid group `X25519MLKEM768` first by default, and outbound handshakes to the main LLM providers negotiate it (§3.2). Its classical half is X25519, but the ML-KEM half carries the security if X25519 falls. What still moves: plain `x25519` and `secp256r1`, which follow it in the default list, are what a peer without the hybrid group gets; JDKs other than the image's (local and dev runs) may lack it; and a classical attack, unlike a future quantum computer, also threatens TLS **authentication** now: a server certificate on P-256 or RSA-2048 could be impersonated today.

**What it does not change.** Everything symmetric — the vault, the vault checksums, the audit HMAC chain, cluster message signing, and the Slack, webhook and alert HMACs — is untouched (see the inventory). The ledger's HMAC canonical forms stay frozen.

**Policy for this plan.** Do the steps that pay off whether or not the classical attack is real, now. Hold the steps that only make sense if it is real (default flips, refusing Ed25519) behind the triggers in §5, and revisit when the promised follow-up guidance or a paper appears. Where a step's attacker must already hold database write access (forging an agent signature on a stored record), it ranks below a step whose attacker only needs the network (a forged OIDC token, a forged DKIM signature).

## 2. Where it stands

| Step | Scope | State |
|---|---|---|
| **PQ-1** | Cryptography inventory and threat model: [`docs/cryptography.md`](../docs/cryptography.md) plus `CryptoInventoryTest`, which fails on any JCA algorithm that is not listed, on unresolvable arguments, on a pinned provider, and on stale entries | **Done** (2026-10-15, `feat/pqc-crypto-inventory`) |
| **PQ-2** | Advisory response in the docs: threat model, operator guidance, no runtime change | **Done** (2026-12-05) |
| **PQ-3** | TLS: startup visibility, an operator knob for named groups, TLS 1.3, the in-repo ingress config, keeping the hybrid group in every JDK EDDI runs on, and what EDDI cannot fix (certificates) | **Done** (2026-12-05) except a handshake capture for the MongoDB, PostgreSQL and NATS drivers. Hybrid key exchange from the JVM is **already live** in the production image (Red Hat backport of JEP 527 into 25.0.x). A per-client `tls.named-groups` key was dropped in Phase 1 of the outbound HTTP work because `java.net.http.HttpClient` discards `namedGroups` |
| **PQ-4a** | Externally reachable signatures: OIDC token algorithm allow-list, DKIM algorithm visibility | **Done** (2026-12-05). OIDC is documented only: `quarkus.oidc.token.signature-algorithm` takes one algorithm |
| **PQ-4b** | Minimum key strength for JWT assertions and S/MIME | **Done** (2026-12-05) |
| **PQ-5a** | Agent signatures on audit entries are versioned (`v<keyVersion>:<signature>`), honour revocation, and are verified by `/auditstore/verify`. Key provisioning, rotation and revocation landed alongside (#1365) | **Done** (2026-11-07 and 2026-11-08, see [`docs/changelog/2026-11.md`](../docs/changelog/2026-11.md)). Its step 7, the signing negative cache (= throughput WS8.1), is recorded in [`docs/changelog/2026-10.md`](../docs/changelog/2026-10.md) |
| **PQ-5b–g** | Crypto-agile agent signing: algorithm on the key, ML-DSA keys, a superseded key state, a downgrade-proof floor, a default flip | 5b–e **done** (2026-12-05): ML-DSA-65/87 keys, `SUPERSEDED`, the minimum algorithm. 5f (hybrid) not planned; 5g (default flip) **open**, §5 |
| **PQ-6** | Audit checkpoints signed with a post-quantum key | Minimal checkpoint **done** (2026-12-06): ML-DSA-87, stored and exportable, off by default. Publication (log and webhook sinks) and an offline verifier implemented on `feat/pqc-checkpoint-publication` (2026-12-07), §3.5. Transparency-log sinks and key lifecycle tooling **open** |
| **PQ-7** | Operations: deployments, identity providers, team keys | **Checklist**, §3.6 |

## 3. Steps

### 3.1 PQ-2 — Advisory response in the docs (days, no runtime change)

1. **Threat model.** Add a third row to the table in [`docs/cryptography.md`](../docs/cryptography.md): a possible *classical* weakness of 256-bit elliptic curves (P-256, X25519, Ed25519). Mark it **reported, not confirmed** and cite the three sources by name. Change "Medium term" for signature forgery to "medium term, possibly sooner", and qualify "Ed25519 stays the default" in the roadmap with a pointer to this plan. Two more roadmap sentences now disagree with this plan: item 2 says the minimum-algorithm policy will *reject* weaker signatures (the audit path reports them as legacy instead, PQ-5e), and item 3 calls checkpoints *optional* (they are the evidence-preserving step, PQ-6). Reword both. Say that a classical attack also reaches TLS *authentication* (certificates), not only key exchange.
2. **Correct the TLS section.** "No hybrid post-quantum group such as `X25519MLKEM768` is available in JSSE on this JDK" is wrong for the production image (§3.2). Replace it with the probe results: the image offers `X25519MLKEM768` first, other JDK 25 builds may not, and the startup log (PQ-3.1) tells which. Update the inventory rows for inbound TLS, outbound TLS, NATS and the database drivers to match, but only after the per-client check in §3.2 item 2.
3. **Inventory column.** Mark the rows that rest on P-256, X25519 or Ed25519 (agent signing, DKIM `ed25519-sha256`, S/MIME on a P-256 certificate, the default TLS groups, ES256 OIDC tokens) so that an operator sees the exposure in one place.
4. **Operator guidance**, in the same page and linked from [`docs/security.md`](../docs/security.md#tls-requirements):
   - Inbound: terminate TLS at a proxy or load balancer that offers `X25519MLKEM768` and TLS 1.3. This is already the recommendation; make it the first line rather than a fallback, and give a verification command (`openssl s_client -groups X25519MLKEM768` against the public endpoint).
   - Certificates EDDI presents or is given (the ingress certificate, S/MIME, NATS mutual TLS, `quarkus.http.ssl`): prefer RSA-3072 or P-384, and ML-DSA where the consuming software supports it. Outbound, the peer's certificate is the peer's choice; say so plainly.
   - OIDC: the issuer chooses the token algorithm. For Keycloak, an RS256 realm key of at least 3072 bits, or ES384, rather than ES256. Point to the allow-list PQ-4a adds.
   - Agent signing: until PQ-5 ships there is no alternative to Ed25519. Say so, and say that agents which sign should be ready to rotate. Do **not** tell operators to revoke Ed25519 keys after rotating: revocation invalidates everything the key ever signed (§3.4, PQ-5d).
   - Cite only verified version numbers and RFC numbers (see §1).
5. **Platform Operator.** Its prompt (`ui/manager/src/lib/operator/system-prompt.ts`, the signing-keys paragraph) names no algorithm and says nothing about TLS groups, so PQ-2 leaves it alone. PQ-5c and PQ-5d are what an admin will ask the operator about ("can this agent use a post-quantum key?", "should I revoke the old key?"), so that PR updates the prompt and bumps `operator-revision.json` (AGENTS.md §4.6).

### 3.2 PQ-3 — TLS

**Facts, probed 2026-12-04** with `SSLContext.getDefault().getDefaultSSLParameters()` and handshakes logged with `-Djavax.net.debug=ssl:handshake`:

| JDK | Default named groups |
|---|---|
| Production image `ubi10/openjdk-25-runtime:1.24` at the pinned digest (Red Hat OpenJDK **25.0.5.1**+2-LTS); `:latest` of the same repository is identical | **`X25519MLKEM768`**, x25519, secp256r1, secp384r1, secp521r1, x448, ffdhe2048…8192 |
| Oracle JDK 25.0.1 (a developer laptop) | x25519, secp256r1, secp384r1, secp521r1, x448, ffdhe2048…8192 — **no hybrid group** |

- From the production image, handshakes to `api.openai.com`, `api.anthropic.com`, `generativelanguage.googleapis.com` and `cloud.mongodb.com` ran TLS 1.3 and logged `X25519MLKEM768` as the last named group of the handshake, which should be the server's choice. Confirm with one packet capture before the docs claim "negotiated". `cloud.mongodb.com` is MongoDB's web console, not an Atlas cluster endpoint; the database drivers still need their own check (item 2).
- [JEP 527](https://openjdk.org/jeps/527) (hybrid key exchange for TLS 1.3) shipped in JDK 27; Red Hat's 25.0.x build carries it. Which upstream 25.0.x update first has it, and whether other vendors' 25 builds (Temurin, which `mise.toml` pins for development) do, is not known yet. The earlier statement in [`docs/cryptography.md`](../docs/cryptography.md#tls-key-exchange) that JDK 25 has no hybrid group is therefore **wrong for the production image**; PQ-2 corrects it.
- Red Hat publishes no `openjdk-27` or `openjdk-27-runtime` image under `ubi9` or `ubi10` (registry 404, 2026-12-04). Moving to JDK 27 is not needed and would mean leaving UBI.

1. **Startup visibility** (the roadmap's item 4). At boot, log the effective named groups and enabled protocols, and whether any hybrid group (name containing `MLKEM`) is present. Expose the same as a gauge, `eddi.tls.hybrid.kex.available` (dotted, like the other metrics). Log a WARN when it is absent. This is how a deployment proves it has hybrid key exchange, and how a JDK without it (a non-image run, a base-image change, an operator's `jdk.tls.namedGroups` that drops it) becomes visible.
2. **Operator knob, global.** The JSSE system property `jdk.tls.namedGroups` should reach every client that leaves the groups at the JDK default: `java.net.http.HttpClient`, the MongoDB, PostgreSQL and NATS drivers, and Vert.x on the JDK engine. *Unverified per client:* confirm with a handshake capture for each before documenting it.
   - **It is JVM-wide, inbound included.** It also restricts what the Vert.x HTTP server offers when EDDI terminates TLS itself (`quarkus.http.ssl*`). Document that, and test an inbound handshake with the strict profile.
   - **Profiles.** Document two: the default, and a **strict** list (`X25519MLKEM768,SecP384r1MLKEM1024,secp384r1,secp521r1,ffdhe3072,ffdhe4096`; check that the image's JSSE supports `SecP384r1MLKEM1024`, which JEP 527 adds but the default list does not include). Strict means "no plain 256-bit curves", the CNSA reading. **Any profile must keep the hybrid group first:** setting `jdk.tls.namedGroups` replaces the default list, so a list without `X25519MLKEM768` switches post-quantum key exchange off. Before recommending it, verify that each endpoint class still connects: the main LLM providers, Atlas, managed PostgreSQL, NATS. Some providers' edges may not offer P-384. Record the results in the docs.
   - **How it is passed.** Through `JDK_JAVA_OPTIONS`, not `JAVA_OPTS_APPEND`. The Dockerfile explains why: `run-java.sh` lets an operator's `JAVA_OPTS` or `JAVA_OPTS_APPEND` replace the image's value wholesale, while the `java` launcher reads `JDK_JAVA_OPTIONS` itself. The image already sets `JDK_JAVA_OPTIONS` for the Jlama Vector API flag, so the docs must show the full value (both flags), and the Helm value must append rather than replace. A Helm change is a chart version bump (AGENTS.md §1).
3. **TLS 1.3.** Hybrid groups exist only in TLS 1.3. `engine/net/SafeSocketConnector` (`TLS_PROTOCOLS`) and the nginx config in `gcp/provision-vm.sh` (`ssl_protocols TLSv1.2 TLSv1.3`) both still allow TLS 1.2. Keep 1.2 for compatibility, but make 1.3-only a documented option, and include it in the strict profile.
4. **In-repo ingress.** `gcp/provision-vm.sh` generates an nginx config with no curve or group setting. Once the nginx/OpenSSL in that image supports it, set `ssl_ecdh_curve X25519MLKEM768:X25519:secp384r1` (verify the directive and the OpenSSL version on the VM image first). This is a script change in this repository, not only an operations item.
5. **Per-client groups.** Leave per-client named groups alone unless an operator needs them. The global property covers the need, and the per-client routes (an `SSLContext` wrapper, or the Vert.x engine — unverified, see [`http-client-consolidation-plan.md`](http-client-consolidation-plan.md) Phase 4 item 5) cost more than they are worth today.
6. **Keep the hybrid group.** No JDK move is needed: the image already has it. What remains is not losing it. `ContainerBaseIT` (or a small new IT on the same image) asserts that the image's default named groups start with `X25519MLKEM768`, so a base-image bump that drops it fails the build rather than a deployment. Find out whether the Temurin 25 build `mise.toml` pins has it; if not, say in the docs that local and `quarkus:dev` runs use classical TLS. Revisit only if Red Hat drops the backport or a later JDK changes the default.
7. **What EDDI cannot fix: certificates.** Restricting key-exchange groups does nothing for *authentication*. Outbound, the peer's certificate chain is the peer's choice; EDDI can at most report it. Inbound, the certificate is the operator's. Optionally, add the peer's leaf key algorithm and size to the startup or connection logs for the LLM provider endpoints, so an operator can see which peers still present P-256 or RSA-2048. Do not refuse them.

### 3.3 PQ-4 — Signatures a third party chooses

EDDI cannot replace these algorithms. It can only restrict, refuse or report them. Every new restriction must be **configurable**, with the current behaviour as the default, because refusing breaks a working integration.

**PQ-4a — reachable from the network, so it comes before PQ-5.** A forged OIDC token or DKIM signature needs no database access.

| Where | Today | Proposed |
|---|---|---|
| OIDC token verification (`quarkus-oidc`) | Any algorithm the issuer's JWKS offers | Document and test Quarkus's `quarkus.oidc.token.signature-algorithm` setting as the allow-list (for example `RS256` with a ≥ 3072-bit realm key, or `ES384`), and show it in [`docs/security.md`](../docs/security.md). Add a startup warning when the JWKS holds only P-256 or RSA-2048 keys. Verify the exact property name and its accepted values against the Quarkus version in `pom.xml` before documenting it |
| `engine/mail/DkimVerifier` | `rsa-sha256` ≥ 1024 bits, `ed25519-sha256` | Verification only, and the sender chooses. Record the algorithm and key size in the verification result and in metrics, so an operator can see how much mail rests on `ed25519-sha256` or RSA-1024. Add no refusal: it would drop legitimate mail. A configurable refusal of `ed25519-sha256` is a §5 trigger action |

**PQ-4b — key-strength floors on configured credentials.**

| Where | Today | Proposed |
|---|---|---|
| `connections/oauth/SigningKey` (RS256 JWT assertions, `private_key_jwt`) | RSA ≥ 2048 | Warn below 3072 in the connection validator. A config `eddi.connections.jwt.min-rsa-bits` (default 2048) for operators who want to refuse. The algorithm is RSA because the token endpoint dictates it: RS256, or PS256 per connection (`oauth.clientAssertionAlgorithm`, added 2026-12-07); ML-DSA once a provider accepts it |
| `engine/mail/SmimeSigner` and `SmimeCertificateCheck` | RSA, or EC on any curve; the digest is always SHA-256 (`SHA256withRSA` / `SHA256withECDSA`) | The certificate check reports the curve or size. Warn on P-256 and RSA < 3072. An `emailControl.smime` minimum (default: accept everything accepted today). Pair the digest with the key: SHA-384 for P-384 (`SHA384withECDSA`), because P-384 with SHA-256 is not CNSA. New algorithm strings go into the inventory and `CryptoInventoryTest` in the same change |

### 3.4 PQ-5 — Crypto-agile agent signing

**Today.**
- `configs/agents/AgentSigningService` hard-codes `Ed25519` (`ALGORITHM`, `isEd25519PublicKey`), and `configs/agents/rest/RestAgentStore` refuses any key that is not Ed25519.
- `AgentPublicKey(version, publicKeyB64, validFromMs, validUntilMs, revoked)` has **no algorithm field**. The legacy unversioned key (`identity.publicKey`, read as version 0) is always Ed25519.
- Signatures bind a `keyVersion`: `SignedEnvelope.keyVersion`, and `v<keyVersion>:` on audit entries. They are stored in group transcripts (`TranscriptEntry`) and in the audit ledger (`agentSignature` / `agent_signature`), not in conversation memory.
- Signing is opt-in per agent (`security.signInterAgentMessages`), and so is verification (`security.requirePeerVerification`, `engine/internal/groups/GroupSigningGuard`).
- **Rotation sets no expiry on the previous key.** `RestAgentStore` creates the new key with `createCurrent`, and the old version stays valid indefinitely.
- **Revocation is retroactive, by design.** It is the response to a compromised key. `GroupSigningGuard` reports a revoked key as `REVOKED` whatever time the signed entry claims, and `AuditAgentSigner` reports `KEY_REVOKED` for an entry once the agent's newest version marks its key revoked. Revocation also deletes the private half from the vault, so if the revoked key is still the one the deployed version signs with, entries go unsigned until a redeploy.
- **An erasure re-signs.** A GDPR reseal (`AuditLedgerService.reseal`) re-signs a verified entry with the key the entry's agent version declared at the entry's time, which needs that key's private half.

**The design rests on one observation.** Every signature already names its key version, and a key version is one key. If the key carries its algorithm, neither the envelope nor the audit format has to change. The verifier looks up the key and verifies with that key's algorithm. Old data keeps verifying exactly as before.

- **PQ-5b — Algorithm on the key.**
  - **The SPKI is the authority.** The public half is a Base64 X.509 SubjectPublicKeyInfo, whose OID already names the algorithm and, for ML-DSA, the parameter set. Add `algorithm` to `AgentPublicKey` as a *declared* value for readers (Manager, MCP, docs): `Ed25519`, `ML-DSA-65` or `ML-DSA-87`. Absent means `Ed25519`, so every stored agent and every old ZIP import reads as before (AGENTS.md §1). On save, the validator derives the algorithm from the SPKI and refuses a key whose declared value disagrees; on read, the derived value wins.
  - **Parameter sets.** `KeyFactory.getInstance("ML-DSA")` parses both ML-DSA-65 and ML-DSA-87 keys, so a check that only parses would accept the wrong set. The validator compares the key's `NamedParameterSpec` with the declared algorithm.
  - **Inventory.** `CryptoInventoryTest` resolves only literal algorithm strings. Map the algorithm enum to literal constants (`"Ed25519"`, `"ML-DSA-65"`, `"ML-DSA-87"`, and the family name `"ML-DSA"` if `KeyFactory` uses it) rather than passing a variable through, and list each in the inventory and in `ALLOWED` in the same change.
  - **API shape.** `AgentSigningService.sign`, `verify`, `signIfKeyPresent`, the key loading and `AgentIdentity.getKeyForVersion` all assume Ed25519 today. They take or return the key's algorithm; the legacy version 0 stays Ed25519.
  - **Rolling upgrades.** A node on an older release reads an ML-DSA key as malformed and refuses to save that agent at all. The release notes must say: upgrade every node before generating the first ML-DSA key. Consider having key generation refuse while the cluster reports an older node, if the cluster membership exposes versions.
- **PQ-5c — ML-DSA keys.** `POST /agentstore/agents/{id}/signing-keys` takes an optional `algorithm`. A key generated as ML-DSA follows the same vault path (`SecretReference` reserved prefix) and the same rotation and revocation.
  - **Size.** Ed25519 signatures are 64 bytes (88 Base64 characters). ML-DSA-65 signatures are 3,309 bytes (4,412 characters) and ML-DSA-87 4,627 bytes (6,172 characters). Public keys: Ed25519 32 bytes raw (44 as SPKI), ML-DSA-65 1,952 raw (1,974 as SPKI), ML-DSA-87 2,592 raw (2,614 as SPKI). Measure the effect on group-transcript documents and on `audit_ledger` rows (three entries per turn for a signing agent) before shipping, on MongoDB and PostgreSQL.
  - **Surfaces.** Show the algorithm in the Manager's key panel. MCP and the Platform Operator see it **read-only**: they deliberately have no key tools ([`docs/agent-signing.md`](../docs/agent-signing.md), `ui/manager/src/lib/operator/tool-scopes.ts`), and this plan does not change that. Check the skills in `integrations/claude-plugin/` (AGENTS.md §4.6 item 5).
- **PQ-5d — Supersession: retire a key without invalidating its past.** Moving an agent from Ed25519 to ML-DSA must not use revocation, because revocation tells every verifier that everything the key ever signed is suspect. Add a third key state, **superseded**:
  - **Precondition: nothing deployed still signs with it.** A signer uses the highest key version *its own agent version* declares (`AgentIdentity.signingKeyVersion()`), and a deployed version keeps declaring the old key until a redeploy. Deleting that private half would repeat revocation's outage: entries unsigned until the redeploy. So a key can be superseded only when a newer key is current **and** no deployed agent version signs with it; otherwise the state is recorded at once but the vault delete waits until that holds.
  - The superseded key then signs nothing new, and its private half is deleted from the vault.
  - **Where the state is read.** Like revocation in `AuditAgentSigner.withdrawnSince`, the superseded state is resolved from the agent's **newest** version, never from the version a signature names: older versions are stored documents that still declare the key as current.
  - **Not by timestamp.** `GroupSigningGuard` checks a key's validity window at the envelope's own `timestampMs`, which the signer chooses. An expiry alone therefore does not stop a forger, who simply backdates. Live group traffic refuses a superseded key whatever time it claims (after a short grace period for turns in flight); only the audit path, which reads history, reports it as legacy.
  - Signatures it made stay verifiable. `/auditstore/verify` reports them as **legacy algorithm** (or "superseded key") rather than verified or revoked, so an auditor can tell old evidence from new without losing it.
  - Rotation (`createCurrent`) should give the previous key a `validUntilMs` as well, so a plain Ed25519-to-Ed25519 rotation also retires the old version. The same precondition applies, and for the reason above the expiry is hygiene, not a defence.
  - **Erasure.** A reseal of an entry signed by a superseded key cannot re-sign with that key. Decide between re-signing with the agent's current key (a new signature over the redacted row, marked as such) and leaving the row with no agent signature but with the redaction marker recording the verification result before redaction. Today's equivalent case (`AGENT_KEY_UNAVAILABLE`) drops the signature; that is acceptable only if the marker records why.
  - **Its limit.** Supersession keeps *honest* old signatures readable. It does not prove they were made before an attack existed: an attacker who can forge Ed25519 and write to the database can also add an entry claiming an old timestamp. Only PQ-6 can tell those apart. Without PQ-6, the docs must say that historical Ed25519 agent signatures are no longer evidence once Ed25519 is broken.
  - Revocation keeps its present, retroactive meaning, for compromise.
- **PQ-5e — Minimum-algorithm floor, and where it is read.** A floor is only downgrade-proof if the attacker cannot choose which configuration it is read from.
  - **The policy.** `security.minimumSignatureAlgorithm` on the agent, plus a deployment-wide `eddi.agents.signing.minimum-algorithm`. The effective floor is the stricter of the two.
  - **Which floor stops whom.** The agent's floor is stored in the database, so it stops a forger who has only Ed25519 (a peer, a replayed or injected envelope), not one who can also write agent documents. Against a database writer only the deployment setting holds, because it lives in the deployment's configuration. The docs say so, and recommend the deployment setting once every signing agent has an ML-DSA key.
  - **Read it from the agent's newest version, never from the version a signature names.** Audit entries carry an `agentVersion` chosen by whoever wrote them, and a group envelope names a key version. Both verifiers resolve the floor from the agent's newest stored version (and the deployment setting), then check the key the signature names against it.
  - **What each path does below the floor.** `GroupSigningGuard` (live traffic) refuses, exactly like a missing signature under `requirePeerVerification`. `/auditstore/verify` (historical evidence) reports the entry as legacy algorithm, not invalid, so raising the floor does not turn an honest ledger red.
  - **Signer side.** Generating or registering a key weaker than the agent's effective floor, or weaker than the agent's newest key, is refused. Lowering the floor is an explicit, audited admin action. Otherwise a single Ed25519 key generation quietly downgrades an agent.
- **PQ-5f — Hybrid or pure.** *Decision needed.* A pure ML-DSA key is native to the JDK and simple. A hybrid (Ed25519 and ML-DSA, both must verify) also survives a break of ML-DSA, but it needs a composite encoding of our own until the IETF composite-signature work settles. **Recommendation:** pure ML-DSA first. Revisit hybrid only if the IETF format is final by the time PQ-5c lands.
- **PQ-5g — Default flip.** Make ML-DSA the default for *new* keys. Hold this behind §5, or ship it with a release once PQ-5b–e have run in a deployment. Existing keys are never rotated automatically: rotation is an admin action, and a key change mid-conversation must not leave a group transcript unverifiable.
- **Peers outside EDDI.** A search of `src/main/java` on 2026-12-03 found no A2A or agent-card code that publishes `AgentPublicKey`, so today only EDDI verifies these signatures. If a key is ever published to external verifiers, the algorithm field becomes protocol-visible and needs a note in [`docs/a2a-protocol.md`](../docs/a2a-protocol.md).

### 3.5 PQ-6 — Audit checkpoints signed with a post-quantum key

This is the roadmap's item 3. A periodic checkpoint signs a Merkle root over publicly recomputable digests of the entries — agent signatures included — with an ML-DSA key whose public half is pinned out of band. Background work runs on `ScheduleFireExecutor` (AGENTS.md §4.2).

**Why it moved up.** It does two jobs, and the advisory raises the second:

1. An auditor can verify the ledger offline, which the symmetric HMAC does not allow. The checkpoint public key authenticates the signed root only; the leaf commits to an entry's HMAC, not its content, so checking an entry's content also needs the ledger HMAC key or a separate public commitment (docs/cryptography.md, Roadmap item 3).
2. It is the only way to keep Ed25519 agent signatures meaningful after a break (PQ-5d, "Its limit"). A checkpoint made *before* the break, under a key the attacker cannot forge, proves which entries and which agent signatures existed at that time. Every checkpoint that does not exist when the break is announced is evidence lost for good. The date a checkpoint carries is the signing node's clock, which an attacker who controls that node can set back: treat a checkpoint as proof that signatures predate the break only together with an independently dated export or publication of its root.

So a **minimal** checkpoint ships early: one deployment-level ML-DSA key, a scheduled root over new entries, the root stored and exposed for export. It does not depend on PQ-5. It needs ML-DSA in the inventory and a vault-held deployment key, not agent keys, so it can land **before** the large PQ-5 PR, and by its own argument it should. Publishing roots outside the deployment (an operator-chosen sink, a transparency log) and offline verification tooling come later. If the minimal checkpoint is not built, PQ-2 must state that historical agent signatures are written off once Ed25519 is broken.

**Publication and offline verification (2026-12-07).** Answers open decision 6: roots leave the deployment, because a database writer can delete the newest checkpoints and nothing after them names them. The design:

1. **Sinks, all off by default** (`eddi.audit.checkpoints.publish.*`). `log`: one INFO line per checkpoint on a dedicated logger (`eddi.audit.checkpoint.publication`) with number, statement hash, root, key id, created, window and leaf count, not the 6 KB signature, so a log pipeline that truncates still keeps the hash. `webhook`: a POST of the verbatim statement, its hash, the Base64 signature, key id and algorithm to an operator URL, through `OutboundHttp` like the alert webhooks (https only, `SsrfPolicy.STRICT`, no redirects, bounded answer), an optional auth header whose value is read from the vault by key name, and an `Idempotency-Key` naming the checkpoint number. A transparency log is a later sink.
2. **What is published.** Only committed checkpoints that verify now (signature under the vault key, chain to the predecessor), after the commit, read back from the store, in number order, stopping at the first one that does not verify or cannot be delivered. At least once. The pass runs at the end of every checkpoint run, also an idle or failed one, so a missed delivery is retried by the next run.
3. **Delivery state is a queue, not evidence.** Per sink and number, the statement hash delivered. It lives outside the signed statement (format v1 is frozen), is never counted as coverage and never shown as proof. A checkpoint whose stored hash differs from the hash delivered for its number (deleted and re-signed), or that is gone, is reported, and the new one is delivered. A database writer can edit this state too: the receiver's copy and the verifier's `--head` check are the detection, not the state. A failed delivery never fails the run or the ledger; each pass has a cap and a time budget. Metric `eddi_audit_checkpoint_publications_total{sink,outcome}`.
4. **Offline verifier**: `tools/audit-checkpoint-verifier/VerifyAuditCheckpoints.java`, one file, JDK 25 only. `fetch` downloads from the existing REST endpoints into a directory; `verify` trusts only the pinned public key file(s) and the key id inside each statement, re-renders each statement from its fields, checks the ML-DSA-87 signature, the `previous` chain from 0 without gaps, the joining windows and the root over the exported leaves, optionally an externally published head (`--head <number>:<hash>`), and, as a separate step, leaves recomputed from exported ledger rows (erasure shape as the service reads it). No new REST endpoint.

### 3.6 PQ-7 — Operations

Not tracked by any test. A checklist for the people who run deployments:

- Staging and customer ingress: offer `X25519MLKEM768` and TLS 1.3, then verify with `openssl s_client`. Ingress certificates: RSA-3072 or P-384.
- Keycloak realms: signing keys RSA ≥ 3072 or ES384. Rotate realm keys that are ES256. The Helm chart's Keycloak template (`helm/`) is in this repository: check whether it pins a realm key algorithm, and change it there if so (chart version bump).
- `gcp/provision-vm.sh`: see PQ-3 item 4.
- SSH and other team keys: follow the post's OpenSSH advice once its version claims are verified.
- Inventory of agents that sign (`security.signInterAgentMessages=true`) per deployment, so PQ-5 rotation knows its scope.

## 4. Order

1. **PQ-2** (docs). Small, and it is what operators need this week. It also corrects [`docs/cryptography.md`](../docs/cryptography.md#tls-key-exchange): the production image already offers `X25519MLKEM768` (§3.2).
2. **PQ-3.1–3.4** (startup visibility, the `JDK_JAVA_OPTIONS` knob with the documented strict profile after the endpoint compatibility check, TLS 1.3 option, the in-repo nginx config).
3. **PQ-4a** (OIDC algorithm allow-list, DKIM visibility): network-reachable forgeries before stored-record forgeries.
4. **PQ-6, minimal checkpoint.** Every week without one is a week of agent signatures that cannot later be shown to predate a break.
5. **PQ-5b, 5c, 5d, 5e** together, in one PR: the algorithm tag without ML-DSA keys is dead weight, ML-DSA keys without a floor do not protect against downgrade, and a migration path without supersession destroys evidence. The Operator prompt update rides with it.
6. **PQ-4b** (JWT and S/MIME floors, SHA-384 for P-384).
7. **PQ-5g** and the rest of **PQ-6**, when §5 says so. **PQ-3.6** (the image test that pins the hybrid group) goes with step 2.

## 5. Triggers that pull steps forward

| If | Then |
|---|---|
| A practical classical attack on Ed25519 is published or confirmed | Ship PQ-5g immediately. Report Ed25519 agent signatures as unverifiable unless a PQ-6 checkpoint that covers them is independently dated (an export or publication of its root) from before the break; only those count as legacy algorithm. A checkpoint made after the break can cover an entry too and proves nothing about when the signature was made. Tell operators to rotate and **supersede**, and to revoke only keys they believe were actually forged with |
| Same for P-256 or X25519 | Make the strict `jdk.tls.namedGroups` profile the image default (after the §3.2 compatibility check). Consider refusing P-256 S/MIME certificates and `ed25519-sha256` DKIM signatures by default. Restrict the OIDC allow-list to ≥ 3072-bit RSA or ES384 by default |
| A base-image update drops `X25519MLKEM768` from the defaults, or Red Hat stops carrying the backport | The PQ-3.6 image test fails; hold the bump, or move to a JDK that implements the group (setting `jdk.tls.namedGroups` cannot restore it: the JDK drops names it does not know) |
| Follow-up guidance (NSA, CISA, or the announced follow-up post) changes the picture | Re-read §1 and re-order §4 |

## 6. Open decisions

1. **PQ-5f:** pure ML-DSA, or a hybrid with Ed25519? (Recommendation: pure first.)
2. **ML-DSA-65 or ML-DSA-87** as the default for new keys? CNSA 2.0 asks for ML-DSA-87. ML-DSA-65 (NIST category 3) is about 30 % smaller: 3,309 against 4,627 bytes per signature.
3. **Erasure of an entry signed by a superseded key** (PQ-5d): re-sign with the current key, or drop the signature and record the prior result in the redaction marker?
4. **Strict TLS profile:** documented opt-in, or the image default? It depends on the endpoint compatibility results and on §5.
5. ~~Non-LTS JDK in the production image?~~ Settled 2026-12-04: not needed. The image's Red Hat JDK 25 already offers hybrid key exchange, and Red Hat publishes no JDK 27 UBI image.
6. ~~**PQ-6 without publication:** is a checkpoint stored only in the deployment's own database enough for the "before the break" proof, or must roots leave the deployment from the start?~~ Settled 2026-12-07: roots leave the deployment (log and webhook sinks, §3.5), because a database writer can delete the newest checkpoints.
