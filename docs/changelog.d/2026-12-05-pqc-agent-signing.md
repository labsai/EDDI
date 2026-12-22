## 🔐 feat(signing): ML-DSA agent keys, superseded keys, and a minimum signature algorithm (2026-12-05)

**Repo:** EDDI (`feat/pqc-agent-signing`)

Steps PQ-5b, 5c, 5d and 5e of the post-quantum plan ([`planning/pqc-readiness-plan.md`](../../planning/pqc-readiness-plan.md)): agent signing is no longer tied to Ed25519. PQ-5g, making ML-DSA the default for new keys, is **not** part of this: Ed25519 stays the default.

> **Rolling upgrade: upgrade every node before using any of it.** A node on an older release reads an ML-DSA key as malformed and refuses to save that agent at all (`400`), and when it rewrites an agent it drops the fields it does not know: a key's `supersededAtMs` and the agent's `security.minimumSignatureAlgorithm`. Finish the upgrade, then generate the first ML-DSA key, supersede a key, or set a minimum.

### What changed and why

**The algorithm is a property of the key (PQ-5b).** Every signature already names its key version, and a key version is one key. So nothing in the signed message, the group-transcript entry or the audit entry format changed: the verifier looks the key up and verifies under that key's algorithm.

- [`SignatureAlgorithm`](../../src/main/java/ai/labs/eddi/configs/agents/crypto/SignatureAlgorithm.java): `Ed25519`, `ML-DSA-65`, `ML-DSA-87`, in strength order. The algorithm is read from the key itself (the X.509 public key, the PKCS#8 private key). Every JCA object is requested by the parameter set's own name, and the parsed key's `NamedParameterSpec` is compared as well, so an ML-DSA-65 key never passes as ML-DSA-87 and an ML-DSA-44 key is no key. The names are literals because `CryptoInventoryTest` resolves only literals; `ALLOWED` and the two agent-signing rows of [`cryptography.md`](../cryptography.md) list them.
- [`AgentPublicKey`](../../src/main/java/ai/labs/eddi/configs/agents/crypto/AgentPublicKey.java) gains `algorithm` (declared, for readers; absent means Ed25519) and `supersededAtMs`. A save refuses a key whose declared algorithm disagrees with its bytes. The legacy unversioned key (`identity.publicKey`, version 0) is always Ed25519, and every verifier refuses anything else declared in its place.
- [`AgentSigningService`](../../src/main/java/ai/labs/eddi/configs/agents/AgentSigningService.java) signs with the algorithm the private key names and verifies with the one the public key names. Its method signatures are unchanged.

**ML-DSA keys (PQ-5c).** `POST /agentstore/agents/{id}/signing-keys` takes an optional `algorithm`. A value that names no algorithm is a `400`, never a silent Ed25519. A key weaker than the agent's newest key or its minimum is refused, so one default key generation cannot downgrade an agent.

**Superseding a key (PQ-5d).** `POST /agentstore/agents/{id}/signing-keys/{keyVersion}/supersede` retires a key that was not compromised, without distrusting what it signed. Revocation stays what it was: retroactive, for a leaked key.

- Refused unless a newer key is current (newest, not revoked, not superseded, inside its window, private half in the vault and matching). The legacy key can be superseded (`identity.publicKeySupersededAtMs`), since the oldest agents are the ones that migrate.
- The state is recorded at once and is read from the agent's **newest** version, like revocation.
- [`GroupSigningGuard`](../../src/main/java/ai/labs/eddi/engine/internal/groups/GroupSigningGuard.java) refuses a superseded key whatever time an entry claims, once `eddi.agents.signing.retired-key-grace` (default `PT2M`) has passed on the verifier's clock since the recorded time. A recorded time ahead of that clock gets no grace and is refused at once.
- `/auditstore/verify` reports its signatures as the new status `AGENT_KEY_LEGACY`, counted in the new `agentSignatureLegacy`, which does not stop a sweep from being intact.
- The private half is deleted once no deployed agent version signs with it ([`RetiredSigningKeys`](../../src/main/java/ai/labs/eddi/configs/agents/RetiredSigningKeys.java)). Until then a deployed version keeps signing, and those entries verify as legacy.
- Generating a key now gives the key it replaces a `validUntilMs` one grace ahead.

**A minimum signature algorithm (PQ-5e).** `security.minimumSignatureAlgorithm` on the agent and `eddi.agents.signing.minimum-algorithm` for the deployment (default `none`, which is the behaviour before this change). The stricter of the two applies, read from the agent's newest version and the deployment's configuration, never from the version a signature or an audit entry names. Below it, the group guard refuses the signature like a missing one, and audit verification reports `AGENT_KEY_LEGACY`.

**Surfaces.** The Manager's key panel shows each key's algorithm and state, offers the algorithm for a new key, and has **Supersede** and the minimum. The Platform Operator's prompt explains supersede against revoke, the algorithms and the minimum (revision bumped); it and MCP stay read-only for keys. The Claude Code skills in `integrations/claude-plugin/` do not mention agent signing and no MCP tool changed, so they needed nothing.

### Design decisions

- **`AGENT_KEY_LEGACY` is one status for both causes** (superseded, or below the minimum), with its own counter. Had it been counted with `agentSignatureUnproven`, every migrated ledger would stop being intact for good, which is the outcome supersession exists to avoid.
- **A save can raise the agent's minimum and never lowers it.** `security` is not engine-owned: every editor's `PUT`, an import merge, a sync and the cascade can write it, and a ZIP exported before the field existed has none. Lowering is `POST /agentstore/agents/{id}/minimum-signature-algorithm/{algorithm}` (`eddi-admin`). The value is in the path because the audit ledger's record of an administrative action holds the method, the path and the status, never the query or the body.
- **Fail closed.** A deployment minimum that names no algorithm fails startup. A stored agent minimum that is unreadable counts as the strictest algorithm. A key whose algorithm cannot be read meets no minimum.
- **The deferred vault delete runs** when a key is superseded, when that call is repeated, and after a deploy or undeploy through the administration API. No timer: a scheduled sweep would read every agent and the vault to learn what a redeploy already says. It keeps the key whenever deployments cannot be read.
- **An erasure of an entry signed with a legacy key drops the signature** rather than signing afresh, decided by the key's state and not by whether the vault could still sign. The redaction marker records what the check found and why the signature is gone, and the redacted row goes on verifying as `AGENT_KEY_LEGACY` (only while the agent's newest version or the minimum makes that key a legacy one: the marker is a claim the holder of the HMAC key could write, so for a current key the row reads `AGENT_SIGNATURE_MISSING`), so an erasure does not turn a migrated agent's entries into missing signatures. The same two marker fields are now written for `AGENT_KEY_UNAVAILABLE`.
- **The floor refuses saves.** A signing agent whose newest key is below the minimum in force cannot be saved, as an agent with no usable key cannot. Setting the deployment minimum therefore needs every signing agent to have a strong enough key first; the docs say so.
- **The deployment's signing policy lives in `AgentSigningService`**, which every verifier already holds, so no constructor of `GroupConversationService`, `RestAgentStore` or `AuditAgentSigner` changed.

### Backward compatibility

Proven against data the previous release wrote, not against data this one signs: [`PreAlgorithmSigningGoldenTest`](../../src/test/java/ai/labs/eddi/engine/internal/groups/PreAlgorithmSigningGoldenTest.java) reads a fixture produced by running that release's own classes (two stored agents, a signed transcript entry under key v1 and under the legacy key v0, and audit signatures in all three stored forms: `v1:`, `v0:` and the plain Base64 of 6.7.0) and requires each to read and verify exactly as before, and a pre-change agent to be written back without any new field.

One existing behaviour changed on purpose: a rotation now sets `validUntilMs` on the key it replaces. One existing test signature changed: `IRestAgentStore.createSigningKey` takes the algorithm as a third argument, so its callers in three test classes pass `null`.

### Storage

Measured by `MongoAgentSigningPersistenceIT` and `PostgresAgentSigningPersistenceIT`, which also read every new field back through each store before verifying with it:

| What one signature adds | Ed25519 | ML-DSA-65 | ML-DSA-87 |
| --- | --- | --- | --- |
| Group-transcript entry, MongoDB (BSON) | 236 B | 4,560 B | 6,320 B |
| Group-transcript entry, PostgreSQL (JSON) | 249 B | 4,573 B | 6,333 B |
| Audit row, MongoDB (BSON) | 112 B | 4,436 B | 6,196 B |
| Audit row, PostgreSQL (row) | 80 B | 4,408 B | 6,168 B |
| One key in the agent document, MongoDB | 168 B | 2,742 B | 3,598 B |
| One key in the agent document, PostgreSQL | 172 B | 2,746 B | 3,602 B |

For scale: a transcript entry with 575 characters of text is 795 B unsigned on MongoDB and 7,115 B with an ML-DSA-87 signature; an audit row with a prompt and an answer of that length is 1,654 B unsigned and 7,850 B signed with ML-DSA-87. A signing agent writes about three audit entries per turn, so ML-DSA-87 adds roughly 19 KB of audit storage per turn, and ML-DSA-65 roughly 13 KB. Signatures do not compress: PostgreSQL stores them at their full size.

Nothing overflows a column or an index: `agent_signature` is `TEXT`, the resource stores hold JSON. The one hard limit is MongoDB's 16 MB per document, which a group conversation's embedded transcript counts against: about 2,350 ML-DSA-87-signed entries of 575 characters fit, against 16,000 signed with Ed25519. A transcript of 1,500 such entries (10.6 MB) stores and loads on both databases. See [`agent-signing.md`](../agent-signing.md#storage).

### What's next

- PQ-5g (ML-DSA as the default for new keys) is held behind the plan's triggers.
- Supersession keeps honest old signatures readable; it does not prove they predate a break of their algorithm. That needs the audit checkpoints of PQ-6.
- `ui/manager/src/test/mocks/openapi-operations.json` was edited by hand for the two new operations; CI's `openapi-snapshot` job regenerates and compares it.

```decision-log
| 2026-12-05 | A signature made with a superseded key, or one below the minimum algorithm, is `AGENT_KEY_LEGACY` in audit verification: counted on its own and compatible with an intact sweep | Moving agents from Ed25519 to ML-DSA must not use revocation, which distrusts everything a key ever signed | Counting it with `agentSignatureUnproven` (every migrated ledger would stay red); reporting it as `VALID` (an auditor could not tell old evidence from new) |
| 2026-12-05 | An agent save can raise `security.minimumSignatureAlgorithm` and never lowers it; lowering is an admin-only endpoint with the value in its path | `security` is written by every editor's save, imports and syncs, and old ZIPs have no such field | Making `security` engine-owned (it holds two flags editors must set); refusing a lower value with `400` (it would break imports of older exports) |
```

- *Review round.* Retired signing keys are now deleted only after checking every running version of the agent (getAllDeployedAgents), not just the latest per environment: an older version running without a deployment record keeps the key it signs with.

## Cluster undeploy keeps a superseded key; a failed merge restores the agent (2026-12-22)

- [`RetiredSigningKeys`](../../src/main/java/ai/labs/eddi/configs/agents/RetiredSigningKeys.java): in a cluster, a version with a shared transient-deployment record (the tombstone of an undeploy included, which lives for `eddi.cluster.deployments.transient-ttl`) keeps its key, because other nodes may still serve it. Deployment records are read from the primary.
- [`RestImportService`](../../src/main/java/ai/labs/eddi/backup/impl/RestImportService.java): a failed merge's rollback restores the agent with `signInterAgentMessages` off when the floor the merge committed refuses the previous key, instead of failing and leaving the imported content.
- [`AuditLedgerService`](../../src/main/java/ai/labs/eddi/engine/audit/AuditLedgerService.java): `verifyEntry(null)` answers `INVALID` again.

## Review round: evidence for erased signatures, unreadable state keeps keys, lost signing is recorded (2026-12-22)

- [`AuditLedgerService`](../../src/main/java/ai/labs/eddi/engine/audit/AuditLedgerService.java): a GDPR redaction that leaves a row without its agent signature keeps that signature in the marker (`originalAgentSignature`), and verification checks it against `originalHmac`. A marker claim alone is no longer believed. A key that is only below the minimum algorithm now signs the redacted row, so lowering the minimum again does not turn an erased row into a missing signature. Redacting an already redacted queued entry again no longer overwrites the marker. A row whose signature cannot be checked (its agent deleted permanently, say) stays `AGENT_KEY_UNAVAILABLE` after an erasure instead of turning into `VALID` or `AGENT_SIGNATURE_MISSING`.
- [`RetiredSigningKeys`](../../src/main/java/ai/labs/eddi/configs/agents/RetiredSigningKeys.java) and [`TransientDeployments`](../../src/main/java/ai/labs/eddi/engine/cluster/TransientDeployments.java): a deployed version or cluster record that cannot be read or decoded keeps every superseded key.
- [`RestImportService`](../../src/main/java/ai/labs/eddi/backup/impl/RestImportService.java) and [`UpgradeExecutor`](../../src/main/java/ai/labs/eddi/backup/impl/UpgradeExecutor.java): turning an existing agent's signing off (sync, merge import, import rollback) writes a `SIGNING_OFF` record into the audit ledger's administrative actions. The save is not blocked, because letting it keep signing on would mean letting a weak key past the save check.

```decision-log
| 2026-12-22 | A GDPR redaction keeps a dropped agent signature as evidence; only a superseded or unavailable key leaves a row unsigned | A marker is a claim the audit HMAC key holder can write, and a verdict must not rest on a minimum that can be lowered again | Trusting the marker's claim; dropping signatures of below-minimum keys |
```

