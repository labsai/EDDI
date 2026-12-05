# Cryptography and Post-Quantum Readiness

> **Status:** Inventory current as of 2026-11-06. Guarded by `CryptoInventoryTest`.

This page lists every cryptographic algorithm EDDI uses, what each one protects, and how exposed it is to a future quantum computer. It also describes what EDDI is doing about that exposure.

**The inventory is enforced, not just documented.** `CryptoInventoryTest` scans `src/main/java` for every algorithm requested from the Java Cryptography Architecture (`Cipher`, `Signature`, `KeyPairGenerator`, `KeyFactory`, `Mac`, `SecretKeyFactory`, `KeyAgreement`, `KEM`, `MessageDigest`, `KeyGenerator`, `SSLContext` and `new SecretKeySpec`). The build fails when:

- the code uses an algorithm that is not listed here;
- an algorithm argument cannot be resolved statically;
- the code pins a JCA provider;
- an entry here is no longer used anywhere.

To add an algorithm, update the table below and the test's allowlist in the same change.

## Threat model

A cryptographically relevant quantum computer would break today's public-key cryptography, such as RSA, elliptic-curve Diffie-Hellman and Ed25519/ECDSA signatures. It would not meaningfully break symmetric ciphers and hashes, because Grover's algorithm only halves their effective strength (AES-256 still offers about 128 bits).

Two attacks follow from that:

| Threat | What it breaks | Urgency for EDDI |
|---|---|---|
| **Harvest now, decrypt later.** Traffic is recorded today and decrypted once a quantum computer exists. | The confidentiality of anything sent over TLS that uses a classical key exchange: conversation content (which may include personal or health data), LLM provider API keys, bearer tokens. | **Now.** Data recorded today stays exposed for as long as it stays sensitive. |
| **Future signature forgery** | Ed25519/ECDSA/RSA signatures, including agent identity envelopes, agent signatures on audit entries, and OIDC tokens. | **Medium term.** It matters most for long-lived evidence such as the audit ledger, which is kept for years. |

**Regulatory direction.** NIST IR 8547 (draft) proposes deprecating quantum-vulnerable public-key algorithms after 2030 and disallowing them after 2035. The EU's coordinated post-quantum roadmap asks member states to start the transition by the end of 2026 and to protect high-risk systems by 2030. Check the current versions of both before relying on these dates.

## Inventory

| Use | Algorithm | Where | Post-quantum status |
|---|---|---|---|
| Secrets vault: envelope encryption of secrets (DEK) and of DEKs (KEK) | AES-256-GCM (`AES/GCM/NoPadding`, keys from `KeyGenerator` `AES`), 12-byte IV, 128-bit tag | `secrets/crypto/EnvelopeCrypto` | ✅ Symmetric, 256-bit key |
| Vault KEK derivation from `EDDI_VAULT_MASTER_KEY` | `PBKDF2WithHmacSHA256`, 600,000 iterations, per-deployment random salt | `secrets/crypto/EnvelopeCrypto`, `VaultSaltManager` | ✅ |
| Vault value checksums (dedup / match without decrypting) | `HmacSHA256` keyed with a random per-deployment key, over tenant id and value. Legacy rows hold a bare `SHA-256`. | `secrets/crypto/VaultChecksum` | ✅ |
| Audit ledger entry integrity | `HmacSHA256` over a versioned canonical form of each entry. The key is configured (`eddi.audit.hmac-key`) or derived from the vault master key with `PBKDF2WithHmacSHA256` and then pinned in the vault (see [Audit Ledger](audit-ledger.md)). | `engine/audit/AuditHmac`, `AuditKeyring` | ✅ Quantum-safe, but symmetric: only a key holder can verify, not a third party |
| Audit ledger keyed pseudonyms for erased users | `HmacSHA256` | `engine/audit/AuditHmac` | ✅ |
| Agent identity and signed inter-agent envelopes | **Ed25519** (an agent's signing key pair comes from `KeyPairGenerator` `Ed25519` when an admin asks for one with `POST /agentstore/agents/{id}/signing-keys`; the private half goes straight to the secrets vault, only the public half is stored on the agent) | `configs/agents/AgentSigningService`, `configs/agents/crypto/SignedEnvelope`, `engine/internal/groups/GroupSigningGuard` | ❌ Classical signature |
| Agent signature on audit entries | **Ed25519**, over `eddi-audit-entry:` and the entry's HMAC, stored as `v<keyVersion>:<signature>` and checked by `/auditstore/verify` against the key the entry's agent version signs with, as long as the agent has not revoked it; a plain signature written by 6.7.0 or earlier is checked over the bare HMAC against the legacy `identity.publicKey` | `engine/audit/AuditAgentSigner` (via `AgentSigningService`) | ❌ Classical signature |
| Slack request verification | `HmacSHA256` (scheme defined by Slack) | `integrations/slack/SlackSignatureVerifier` | ✅ |
| Signed webhook channel: inbound request verification | `HmacSHA256` (`X-Eddi-Signature` or a provider's scheme) | `integrations/webhook/WebhookSignatureVerifier` (via `integrations/channels/HmacSignatures`) | ✅ |
| Alert webhook delivery: signature on outbound alerts | `HmacSHA256` over timestamp and body | `engine/alerts/AlertSenders` (via `integrations/channels/HmacSignatures`) | ✅ |
| Cluster control-plane messages (node RPCs, replies, cluster events) | `HmacSHA256` signature with a shared `eddi.cluster.signing.key`, body hashed with `SHA-256`; user-id hashes on NATS sealed with `AES/GCM/NoPadding` under a key derived from it | `engine/cluster/ClusterMessageSigner` (see [Clustering](clustering.md)) | ✅ |
| HITL oversight sampling decision | `HmacSHA256` keyed from the audit signing key (or a random per-node key) | `engine/hitl/oversight/samples/SamplingKey` | ✅ |
| Inbound mail sender authentication: DKIM signature **verification** only (DKIM is never signed by EDDI) | RSA-SHA256 (`Signature` `SHA256withRSA`, keys from `KeyFactory` `RSA`, at least 1024 bits; `rsa-sha1` refused) and **Ed25519** (RFC 8463), body hash `SHA-256`. Each result records the algorithm and the key size, and `eddi_email_dkim_signatures_total{algorithm, key_bits, outcome}` counts them, so an operator can see how much mail rests on `ed25519-sha256` or RSA-1024 ([Metrics](metrics.md)). Nothing is refused for its algorithm: that would drop legitimate mail | `engine/mail/DkimVerifier`, `engine/mail/SenderAuthenticator` | ❌ Classical signature, chosen by the sending domain rather than by EDDI |
| Outbound mail: S/MIME signing of replies (`emailControl.smime.sign`) and a probe signature that checks the certificate matches its private key | CMS `SignedData` (RFC 8551 clear-signed `multipart/signed`), keys and certificates from a `SMIME_SIGNING` connection; no encryption, and no SMIMECapabilities attribute. The digest follows the key: `SHA256withRSA` (PKCS#1 v1.5) for RSA of any size, `SHA256withECDSA` for P-256, `SHA384withECDSA` for P-384, `SHA512withECDSA` for P-521. The certificate check reports the curve or size and warns (`email.smime-weak-key`) on P-256 and RSA below 3072 bits; `emailControl.smime.minimumKey: "strong"` refuses them ([Email integration](email-integration.md#smime-signing)) | `engine/mail/SmimeSigner`, `engine/mail/SmimeCertificateCheck` | ❌ Classical signature, chosen by the certificate the operator supplies |
| Content hashes, cache keys, idempotency and dedup keys | `SHA-256` | `MessageDigest` call sites across the codebase | ✅ Not used for secrecy |
| HITL plan binding — the `planHash` a decision must match (integrity of what an approval lets run, not secrecy) | `SHA-256` over a canonical JSON document; a tool-call plan includes a 128-bit per-pause nonce from `SecureRandom`, never served, so the published hash is no guessing oracle over the raw arguments | `engine/hitl/HitlPlanHash` | ✅ |
| NATS client TLS context | `SSLContext` `TLS` with the configured NATS key and trust stores, or the JDK defaults when none are set | `engine/cluster/NatsConnectionManager` | ❌ Classical key exchange, from the JDK (see below) |
| OIDC / JWT verification | RS256, ES256 and similar, as chosen by the issuer (for example Keycloak). `quarkus.oidc.token.signature-algorithm` restricts it to one algorithm; the key size stays the issuer's choice ([Security](security.md#token-signature-algorithm)) | `quarkus-oidc` configuration | ❌ Classical signature, decided by the identity provider rather than by EDDI |
| OAuth JWT assertions a connection signs (`oauth.privateKey`: the `jwt-bearer` grant and `private_key_jwt`) | RS256 (`Signature` `SHA256withRSA`, keys from `KeyFactory` `RSA`), the only algorithm the token endpoints accept. RSA of at least 2048 bits, raised by `eddi.connections.jwt.min-rsa-bits`; below 3072 bits a WARN once per connection ([Configuration](configuration-reference.md)) | `connections/oauth/SigningKey`, `connections/oauth/JwtAssertions` | ❌ Classical signature, with a key the operator supplies |
| Inbound TLS (HTTP server) | JDK JSSE through Vert.x | `quarkus.http.ssl*` configuration, or a reverse proxy | ❌ Classical key exchange |
| Outbound TLS (LLM providers, HTTP calls, MCP, A2A, Slack, agent sync) | JDK JSSE (`java.net.http.HttpClient`) and Vert.x | — | ❌ Classical key exchange |
| Database and NATS TLS | MongoDB, PostgreSQL and NATS drivers on JDK JSSE | Connection strings | ❌ Classical key exchange |

All algorithms come from the JDK's own providers: EDDI never registers BouncyCastle as a JCA provider and never names it in a `getInstance` call. BouncyCastle is on the classpath in two roles. It arrives transitively through the NATS client. And `bcprov`, `bcpkix`, `bcutil` and `bcjmail` are declared directly in `pom.xml` for S/MIME, as a library for reading PEM and PKCS#12 material and building and verifying the CMS and S/MIME structures; the signature and digest calls under them still run on the JDK providers. The one exception is the decryption of an encrypted PKCS#8 PEM key, which uses a private `BouncyCastleProvider` instance that is not registered.

## What is quantum-safe today

**Safe:** everything symmetric, which covers the secrets vault, the vault checksums, the HMAC integrity of the audit ledger, cluster message signing, and the Slack, webhook and alert signatures.

**Not yet safe:** the Ed25519 agent signatures, and every TLS connection. TLS is the more urgent of the two, because it is exposed to harvest-now-decrypt-later.

### TLS key exchange

EDDI runs on JDK 25. Its TLS stack (JSSE) offers only classical key-exchange groups by default:

```text
x25519, secp256r1, secp384r1, secp521r1, x448, ffdhe2048 … ffdhe8192
```

No hybrid post-quantum group such as `X25519MLKEM768` is available in JSSE on this JDK. The JDK *does* already ship the post-quantum primitives: ML-KEM (FIPS 203) and ML-DSA (FIPS 204) have been available through the standard JCA since JDK 24. Only their use inside TLS is missing.

Until EDDI runs on a JDK whose JSSE offers a hybrid group:

- **Inbound:** to get post-quantum key exchange today, terminate TLS at a reverse proxy or load balancer that supports `X25519MLKEM768`, such as one built on OpenSSL 3.5 or later, or BoringSSL. Terminating TLS at a proxy is already the recommended deployment (see [Security → TLS Requirements](security.md#tls-requirements)). Post-quantum TLS at EDDI itself protects nothing if a classical proxy sits in front of it.
- **Outbound:** connections from EDDI to LLM providers, MCP servers, databases and NATS use the JDK's defaults. They will offer a hybrid group once the base image moves to a JDK that ships one, with no code change.

## Roadmap

EDDI's post-quantum work is aimed at these outcomes:

1. **A maintained inventory.** This page, together with `CryptoInventoryTest`.
2. **Crypto-agile agent signing.** Agent keys will be able to use ML-DSA-65 or a hybrid of Ed25519 and ML-DSA-65. A per-agent *minimum algorithm* policy will reject signatures from weaker keys, so that an attacker who can forge Ed25519 cannot downgrade a migrated agent. Ed25519 stays the default.
3. **Audit evidence that third parties can verify.** Optional checkpoints will sign a Merkle root of publicly recomputable digests of the entries with a post-quantum key. An auditor can then check the ledger offline with a public key pinned out of band, which the symmetric HMAC alone does not allow.
4. **TLS visibility.** EDDI will log at startup whether hybrid post-quantum key exchange is available, and the documentation will give verified guidance for inbound TLS.

The ledger's HMAC canonical forms are frozen and will not change as part of this work. Existing configurations and stored data will keep verifying exactly as before.

## See Also

- [Security](security.md): authentication, SSRF protection, TLS requirements
- [Secrets Vault](secrets-vault.md): envelope encryption and key rotation
- [Audit Ledger](audit-ledger.md): HMAC signing, key rotation, verification
- [Group Conversations](group-conversations.md): signed inter-agent messages
