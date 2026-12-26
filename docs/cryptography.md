# Cryptography and Post-Quantum Readiness

> **Status:** Inventory current as of 2026-12-18. Guarded by `CryptoInventoryTest`.

This page lists every cryptographic algorithm EDDI uses, what each one protects, and how exposed it is to a future quantum computer. It also describes what EDDI is doing about that exposure.

**The inventory is enforced, not just documented.** `CryptoInventoryTest` scans `src/main/java` for every algorithm requested from the Java Cryptography Architecture (`Cipher`, `Signature`, `KeyPairGenerator`, `KeyFactory`, `Mac`, `SecretKeyFactory`, `KeyAgreement`, `KEM`, `MessageDigest`, `KeyGenerator`, `SSLContext` and `new SecretKeySpec`). The build fails when:

- the code uses an algorithm that is not listed here;
- an algorithm argument cannot be resolved statically;
- the code pins a JCA provider;
- an entry here is no longer used anywhere.

To add an algorithm, update the table below and the test's allowlist in the same change.

## Threat model

A cryptographically relevant quantum computer would break today's public-key cryptography, such as RSA, elliptic-curve Diffie-Hellman and Ed25519/ECDSA signatures. It would not meaningfully break symmetric ciphers and hashes, because Grover's algorithm only halves their effective strength (AES-256 still offers about 128 bits).

Two attacks follow from that, and a third, classical one has been reported:

| Threat | What it breaks | Urgency for EDDI |
|---|---|---|
| **Harvest now, decrypt later.** Traffic is recorded today and decrypted once a quantum computer exists. | The confidentiality of anything sent over TLS that uses a classical key exchange: conversation content (which may include personal or health data), LLM provider API keys, bearer tokens. | **Now.** Data recorded today stays exposed for as long as it stays sensitive. |
| **Future signature forgery** | Ed25519/ECDSA/RSA signatures, including agent identity envelopes, agent signatures on audit entries, and OIDC tokens. | **Medium term, possibly sooner** (next row). It matters most for long-lived evidence such as the audit ledger, which is kept for years. |
| **A classical weakness of 256-bit elliptic curves** (P-256, X25519, Ed25519). **Reported, not confirmed.** | Signatures and key exchanges on those curves, without a quantum computer: Ed25519 agent signatures, ES256 tokens, P-256 certificates, and the classical TLS groups `x25519` and `secp256r1`. Unlike the quantum threat it would also reach TLS **authentication** today: a server certificate on P-256 could be impersonated, which no key-exchange setting prevents. | **Unknown; prepare now.** Three sources, of different weight: the NSA Cybersecurity Advisory of 2026-12-01 on moving to post-quantum cryptography, written for National Security Systems; a joint ONCD, NSA and CISA statement the same day that cryptanalytic advances were disclosed to the US government and are *not an immediate and widespread threat*; and Filippo Valsorda's reading of the advisory ([words.filippo.io/nsa-advisory](https://words.filippo.io/nsa-advisory/), 2026-12-02), which infers from the curves the advisory leaves out that P-256 and Curve25519 are probably weakened. The last is an inference, not a confirmed result. |

**What EDDI does about the third row.** The steps that pay off whether or not the weakness is real happen now: hybrid post-quantum TLS key exchange is on by default in the production image and visible at startup ([TLS key exchange](#tls-key-exchange)), the rows that rest on these curves are listed in one place ([Exposure to a classical break of 256-bit curves](#exposure-to-a-classical-break-of-256-bit-curves)), and the [operator guidance](#operator-guidance) says what to change in a deployment. Steps that only make sense if it is confirmed, such as refusing Ed25519 or making the strict TLS profile the default, wait for confirmation.

**Regulatory direction.** NIST IR 8547 (draft) proposes deprecating quantum-vulnerable public-key algorithms after 2030 and disallowing them after 2035. The EU's coordinated post-quantum roadmap asks member states to start the transition by the end of 2026 and to protect high-risk systems by 2030. Check the current versions of both before relying on these dates.

## Inventory

| Use | Algorithm | Where | Post-quantum status |
|---|---|---|---|
| Secrets vault: envelope encryption of secrets (DEK) and of DEKs (KEK) | AES-256-GCM (`AES/GCM/NoPadding`, keys from `KeyGenerator` `AES`), 12-byte IV, 128-bit tag | `secrets/crypto/EnvelopeCrypto` | ✅ Symmetric, 256-bit key |
| Vault KEK derivation from `EDDI_VAULT_MASTER_KEY` | `PBKDF2WithHmacSHA256`, 600,000 iterations, per-deployment random salt | `secrets/crypto/EnvelopeCrypto`, `VaultSaltManager` | ✅ |
| Vault value checksums (dedup / match without decrypting) | `HmacSHA256` keyed with a random per-deployment key, over tenant id and value. Legacy rows hold a bare `SHA-256`. | `secrets/crypto/VaultChecksum` | ✅ |
| Audit ledger entry integrity | `HmacSHA256` over a versioned canonical form of each entry. The key is configured (`eddi.audit.hmac-key`) or derived from the vault master key with `PBKDF2WithHmacSHA256` and then pinned in the vault (see [Audit Ledger](audit-ledger.md)). | `engine/audit/AuditHmac`, `AuditKeyring` | ✅ Quantum-safe, but symmetric: only a key holder can verify, not a third party |
| Audit ledger keyed pseudonyms for erased users | `HmacSHA256` | `engine/audit/AuditHmac` | ✅ |
| Configuration change note digest in admin-action records (`noteDigest`) | `HmacSHA256` over the length-prefixed changeset id and the note, under a key derived from the audit signing key with its own label; covered by the record's HMAC (see [Audit Ledger](audit-ledger.md#administrative-actions)) | `engine/audit/AuditHmac` | ✅ |
| Agent identity and signed inter-agent envelopes | **ML-DSA-65** (the default for new keys), **ML-DSA-87** (both FIPS 204, pure, no hybrid) or **Ed25519**, chosen per key. Keys made before 6.8 are Ed25519. An agent's signing key pair comes from `KeyPairGenerator` `Ed25519`, `ML-DSA-65` or `ML-DSA-87` when an admin asks for one with `POST /agentstore/agents/{id}/signing-keys` (`?algorithm=`); the private half goes straight to the secrets vault, only the public half is stored on the agent. Keys are read with `KeyFactory` and signatures made and checked with `Signature` under the same three names, always the parameter set's own name, so a key of one ML-DSA parameter set never passes as another. The algorithm is read from the key itself (its X.509 or PKCS#8 encoding), not from a label. A minimum algorithm per agent and per deployment refuses weaker keys (see [Agent Signing Keys](agent-signing.md#algorithms)) | `configs/agents/crypto/SignatureAlgorithm`, `configs/agents/AgentSigningService`, `configs/agents/crypto/SignedEnvelope`, `engine/internal/groups/GroupSigningGuard` | ❌ Classical signature with an Ed25519 key; ✅ with an ML-DSA key |
| Agent signature on audit entries | The algorithm of the agent key that signs: **Ed25519**, **ML-DSA-65** or **ML-DSA-87**. Over `eddi-audit-entry:` and the entry's HMAC, stored as `v<keyVersion>:<signature>` and checked by `/auditstore/verify` against the key the entry's agent version signs with, as long as the agent has not revoked it; a signature under a key the agent has superseded, or one below the minimum algorithm in force, verifies and is reported as `AGENT_KEY_LEGACY`. A plain signature written by 6.7.0 or earlier is checked over the bare HMAC against the legacy `identity.publicKey`, which is always Ed25519 | `engine/audit/AuditAgentSigner` (via `AgentSigningService`) | ❌ Classical signature with an Ed25519 key; ✅ with an ML-DSA key |
| Audit ledger checkpoints (optional, `eddi.audit.checkpoints.enabled`): signature over a Merkle root of the ledger's entries, including their HMACs and agent signatures | **ML-DSA-87** (FIPS 204, no pre-hash, empty context; `Signature`, `KeyPairGenerator` and `KeyFactory` `ML-DSA-87`), one deployment key pair per key version, private half sealed in the secrets vault; leaves, tree (RFC 6962) and statement hashed with `SHA-256` (see [Audit Ledger](audit-ledger.md#checkpoints)) | `engine/audit/checkpoint/AuditCheckpointKeys`, `AuditCheckpointFormat`; the offline verifier [`tools/audit-checkpoint-verifier`](../tools/audit-checkpoint-verifier/README.md) (outside `src/main`, JDK `ML-DSA-87` and `SHA-256` only) | ✅ Post-quantum signature, verifiable by a third party with the public key |
| Slack request verification | `HmacSHA256` (scheme defined by Slack) | `integrations/slack/SlackSignatureVerifier` | ✅ |
| Signed webhook channel: inbound request verification | `HmacSHA256` (`X-Eddi-Signature` or a provider's scheme) | `integrations/webhook/WebhookSignatureVerifier` (via `integrations/channels/HmacSignatures`) | ✅ |
| Alert webhook delivery: signature on outbound alerts | `HmacSHA256` over timestamp and body | `engine/alerts/AlertSenders` (via `integrations/channels/HmacSignatures`) | ✅ |
| Cluster control-plane messages (node RPCs, replies, cluster events) | `HmacSHA256` signature with a shared `eddi.cluster.signing.key`, body hashed with `SHA-256`; user-id hashes on NATS sealed with `AES/GCM/NoPadding` under a key derived from it | `engine/cluster/ClusterMessageSigner` (see [Clustering](clustering.md)) | ✅ |
| HITL oversight sampling decision | `HmacSHA256` keyed from the audit signing key (or a random per-node key) | `engine/hitl/oversight/samples/SamplingKey` | ✅ |
| Configuration change context forwarded over the internal loopback (`X-EDDI-Change-Context`) | `HmacSHA256` under a random key generated at startup and never stored, so only the same process verifies it (see [Configuration Change History](config-change-history.md)) | `configs/changes/ChangeContextCodec` | ✅ |
| Inbound mail sender authentication: DKIM signature **verification** only (DKIM is never signed by EDDI) | RSA-SHA256 (`Signature` `SHA256withRSA`, keys from `KeyFactory` `RSA`, at least 1024 bits; `rsa-sha1` refused) and **Ed25519** (RFC 8463), body hash `SHA-256`. Each result records the algorithm and the key size, and `eddi_email_dkim_signatures_total{algorithm, key_bits, outcome}` counts them, so an operator can see how much mail rests on `ed25519-sha256` or RSA-1024 ([Metrics](metrics.md)). Nothing is refused for its algorithm: that would drop legitimate mail | `engine/mail/DkimVerifier`, `engine/mail/SenderAuthenticator` | ❌ Classical signature, chosen by the sending domain rather than by EDDI |
| Outbound mail: S/MIME signing of replies (`emailControl.smime.sign`) and a probe signature that checks the certificate matches its private key | CMS `SignedData` (RFC 8551 clear-signed `multipart/signed`), keys and certificates from a `SMIME_SIGNING` connection; no encryption, and no SMIMECapabilities attribute. The digest follows the key: `SHA256withRSA` (PKCS#1 v1.5) for RSA of any size, `SHA256withECDSA` for P-256, `SHA384withECDSA` for P-384, `SHA512withECDSA` for P-521. The certificate check reports the curve or size and warns (`email.smime-weak-key`) on P-256 and RSA below 3072 bits; `emailControl.smime.minimumKey: "strong"` refuses them ([Email integration](email-integration.md#smime-signing)) | `engine/mail/SmimeSigner`, `engine/mail/SmimeCertificateCheck` | ❌ Classical signature, chosen by the certificate the operator supplies |
| Content hashes, cache keys, idempotency and dedup keys | `SHA-256` | `MessageDigest` call sites across the codebase | ✅ Not used for secrecy |
| Google Drive ingestion: change detection against the checksum Drive reports for a file | `MD5` (the algorithm of Drive's `md5Checksum`, chosen by Google), over the downloaded bytes, compared with the listed value | `modules/ingestion/drive/GoogleDriveSourceConnector` | ✅ Not used for secrecy or integrity against an attacker: it only tells whether a file changed since it was listed |
| HITL plan binding — the `planHash` a decision must match (integrity of what an approval lets run, not secrecy) | `SHA-256` over a canonical JSON document; a tool-call plan includes a 128-bit per-pause nonce from `SecureRandom`, never served, so the published hash is no guessing oracle over the raw arguments | `engine/hitl/HitlPlanHash` | ✅ |
| NATS client TLS context | `SSLContext` `TLS` with the configured NATS key and trust stores, or the JDK defaults when none are set | `engine/cluster/NatsConnectionManager` | ⚠️ The JDK's default named groups, so `X25519MLKEM768` in the production image; verified against NATS 2.12; NATS 2.11 has no hybrid group (see [TLS key exchange](#tls-key-exchange)) |
| OIDC / JWT verification | RS256, ES256 and similar, as chosen by the issuer (for example Keycloak). `quarkus.oidc.token.signature-algorithm` restricts it to one algorithm; the key size stays the issuer's choice ([Security](security.md#token-signature-algorithm)) | `quarkus-oidc` configuration | ❌ Classical signature, decided by the identity provider rather than by EDDI |
| OAuth JWT assertions a connection signs (`oauth.privateKey`: the `jwt-bearer` grant and `private_key_jwt`) | RS256 (`Signature` `SHA256withRSA`, keys from `KeyFactory` `RSA`), or — for a `private_key_jwt` client assertion whose connection sets `oauth.clientAssertionAlgorithm` to `PS256` — RSASSA-PSS (`Signature` `RSASSA-PSS`, SHA-256, MGF1 with SHA-256, 32-byte salt). RSA of at least 2048 bits, raised by `eddi.connections.jwt.min-rsa-bits`; below 3072 bits a WARN once per connection ([Configuration](configuration-reference.md)). See [OAuth client assertions](#oauth-client-assertions) | `connections/oauth/SigningKey`, `connections/oauth/JwtAssertions` | ❌ Classical signature, with an algorithm the token endpoint dictates and a key the operator supplies |
| Inbound TLS (HTTP server) | At the reverse proxy (recommended), or JDK JSSE through Vert.x | The proxy's configuration, or `quarkus.http.ssl*` | ⚠️ Whatever the proxy offers. When EDDI terminates TLS itself: the JDK's default named groups, so hybrid `X25519MLKEM768` from the production image's JDK (verified with `openssl s_client`; see [TLS key exchange](#tls-key-exchange)) |
| Outbound TLS (LLM providers, HTTP calls, MCP, A2A, Slack, agent sync) | JDK JSSE (`java.net.http.HttpClient`) and Vert.x | — | ✅ Hybrid `X25519MLKEM768` from the production image's JDK, verified for `java.net.http.HttpClient`; falls back to a classical group when the server has no hybrid one. Classical on a JDK without the group. The Vert.x client on the JDK engine behaves the same |
| Mail (IMAP, SMTP) | JDK JSSE `SSLSocket`, TLS 1.3 and 1.2 (`eddi.email.tls13-only` for 1.3 only) | `engine/net/SafeSocketConnector` | ✅ Hybrid `X25519MLKEM768` from the production image's JDK, verified against Gmail; classical where the server has no hybrid group, and always with TLS 1.2 |
| Database and NATS TLS | MongoDB, PostgreSQL and NATS drivers on JDK JSSE | Connection strings | ⚠️ All three drivers offer `X25519MLKEM768` from the production image, verified per driver. Whether it is used is the server's choice, and common server defaults do not have it (see [TLS key exchange](#tls-key-exchange)). Managed databases are not verified |

All algorithms come from the JDK's own providers: EDDI never registers BouncyCastle as a JCA provider and never names it in a `getInstance` call. BouncyCastle is on the classpath in two roles. It arrives transitively through the NATS client. And `bcprov`, `bcpkix`, `bcutil` and `bcjmail` are declared directly in `pom.xml` for S/MIME, as a library for reading PEM and PKCS#12 material and building and verifying the CMS and S/MIME structures; the signature and digest calls under them still run on the JDK providers. The one exception is the decryption of an encrypted PKCS#8 PEM key, which uses a private `BouncyCastleProvider` instance that is not registered.

### Exposure to a classical break of 256-bit curves

The rows above that rest on P-256, X25519 or Ed25519, and so on the [reported, unconfirmed classical weakness](#threat-model). Everything symmetric is unaffected.

| What | Curve | Who chooses it | What to do now |
|---|---|---|---|
| Agent identity, signed inter-agent envelopes, agent signatures on audit entries | Ed25519, for keys made before 6.8 and any made with `algorithm=Ed25519` since | EDDI: per key, ML-DSA-65 (the default for new keys), ML-DSA-87 or Ed25519 | See [operator guidance](#operator-guidance): give signing agents an ML-DSA key and supersede the Ed25519 one (revoke it instead if it may have leaked) |
| DKIM verification of inbound mail, `ed25519-sha256` | Ed25519 | The sending domain | Nothing in EDDI; the sender's choice |
| S/MIME signing of outbound mail with a P-256 certificate | P-256 | The operator, through the certificate | Use an RSA-3072 or P-384 certificate |
| OIDC tokens signed ES256 | P-256 | The identity provider | Prefer RS256 with a key of at least 3072 bits, or ES384, at the provider |
| TLS key exchange when the peer has no hybrid group | X25519, P-256 (`x25519`, `secp256r1`) | The JDK default list, then the peer | See [TLS key exchange](#tls-key-exchange): the strict profile removes them |
| TLS server certificates on P-256 (authentication, not key exchange) | P-256 | The peer, or the operator for the ingress | Inbound: issue RSA-3072 or P-384. Outbound: the peer's choice, see [certificates](#certificates-what-eddi-cannot-fix) |

## What is quantum-safe today

**Safe:** everything symmetric, which covers the secrets vault, the vault checksums, the HMAC integrity of the audit ledger, cluster message signing, and the Slack, webhook and alert signatures.

**Key exchange in the production image:** outbound TLS from the published image already offers the hybrid post-quantum group `X25519MLKEM768`, and the major LLM providers choose it (next section). It falls back to a classical group for a peer without it, and a run on another JDK may not offer it at all.

**Agent signatures:** safe only for an agent whose key is ML-DSA-65 or ML-DSA-87. New keys are ML-DSA-65 by default, but a key made before 6.8 stays Ed25519 until an admin replaces it, and audit checkpoints (ML-DSA-87, off by default) are the only post-quantum record of what older Ed25519 signatures covered.

**Not yet safe:** Ed25519 agent signatures; inbound TLS unless the proxy in front of EDDI offers a hybrid group; and TLS *authentication*, which rests on the certificates each side presents.

### TLS key exchange

EDDI runs on JDK 25. Which TLS key-exchange groups it offers depends on the JDK build, not on EDDI's code. Probed with `SSLContext.getDefault().getDefaultSSLParameters()` on 2026-12-04 and 2026-12-05:

| JDK | Default named groups |
|---|---|
| The production image, `ubi10/openjdk-25-runtime:1.24` at the pinned digest (Red Hat OpenJDK 25.0.5.1+2-LTS) | **`X25519MLKEM768`**, x25519, secp256r1, secp384r1, secp521r1, x448, ffdhe2048 … ffdhe8192 |
| Eclipse Temurin 25.0.5.1+2-LTS (`eclipse-temurin:25-jre` on 2026-12-05, and the build `mise.toml` pins) | **`X25519MLKEM768`** first, the same list |
| Eclipse Temurin 25.0.4.1+1-LTS, Temurin 25.0.1 and Oracle JDK 25.0.1 | x25519, secp256r1, secp384r1, secp521r1, x448, ffdhe2048 … ffdhe8192 — **no hybrid group** |

`X25519MLKEM768` combines ML-KEM-768 (FIPS 203) with X25519: the session stays secret as long as either half holds, so it protects against harvest-now-decrypt-later and against a classical break of X25519 alike. It exists only in TLS 1.3. Local runs (`quarkus:dev`, the jar on a developer JDK) therefore use classical key exchange unless their JDK has the group, and log the WARN described below; the image test keeps the published image from losing it.

**What was verified from the production image**, reading the server's choice (the `key_share` of the ServerHello) from `-Djavax.net.debug=ssl:handshake`:

| Client in EDDI | Peers | Server chose |
|---|---|---|
| `java.net.http.HttpClient` (LLM providers, outbound HTTP) | `api.openai.com`, `api.anthropic.com`, `generativelanguage.googleapis.com`, `api.mistral.ai` | `X25519MLKEM768`, TLS 1.3, with the strict profile below; OpenAI and Anthropic also checked with the default groups |
| `SSLSocket`, as the mail connector (`SafeSocketConnector`) uses it | `imap.gmail.com:993`, `smtp.gmail.com:465` | `X25519MLKEM768`, TLS 1.3, with the strict profile and TLS 1.3 only |
| the same | `outlook.office365.com:993` | `secp384r1` under the strict profile: this server offers no hybrid group |
| The HTTP server, when EDDI terminates TLS itself (`quarkus.http.ssl*`), probed with `openssl s_client` (OpenSSL 3.5.5) against the 6.7.1 image, which has the same JDK | — | `X25519MLKEM768` by default. With the strict profile: `X25519MLKEM768` or `SecP384r1MLKEM1024`, and a client offering only X25519 is refused |

**Database, NATS and Vert.x clients**, captured the same way on 2026-12-22 with the driver versions EDDI had then (MongoDB driver 5.14.0, pgjdbc 42.7.15, jnats 2.27.0, Vert.x 5.2.3). Every one of them offers the JDK's list unchanged, `X25519MLKEM768` first, and follows `jdk.tls.namedGroups`. What is negotiated depends on the server:

| Client in EDDI | Server | Default groups | Strict profile |
|---|---|---|---|
| MongoDB driver, sync and reactive | A TLS proxy on OpenSSL 3.5 in front of MongoDB 7 | `X25519MLKEM768` | `X25519MLKEM768` |
| MongoDB driver, sync | MongoDB 7 itself (the `mongo:7` image, OpenSSL 3.0) | `x25519` | `secp384r1` |
| PostgreSQL driver | PostgreSQL 18 with `ssl_groups = 'X25519MLKEM768:X25519:prime256v1'` | `X25519MLKEM768` | `X25519MLKEM768` |
| PostgreSQL driver | PostgreSQL 18 with its default `ssl_groups` (`X25519:prime256v1`) | `x25519` | **Handshake refused** |
| NATS client | NATS 2.12 | `X25519MLKEM768` | `X25519MLKEM768` |
| NATS client | NATS 2.11, which EDDI's compose files pin and which has no hybrid group | `x25519` | `secp384r1` |
| Vert.x HTTP client (JDK engine) | An HTTPS test server on OpenSSL 3.5 | `X25519MLKEM768` | `X25519MLKEM768` |

So EDDI's side is ready, and the server decides. To get hybrid key exchange to the datastore, use PostgreSQL 18 built with OpenSSL 3.5 and set `ssl_groups`, NATS 2.12, or a TLS proxy with OpenSSL 3.5 in front of MongoDB. PostgreSQL before 18 has no `ssl_groups`; its `ssl_ecdh_curve` names a single curve, `prime256v1` by default (read from PostgreSQL 16), so the strict profile shares no group with it either; `secp384r1` should fix that but was not tested. Managed services (Atlas, RDS and similar) were not tested.

**At startup** EDDI logs the effective list, for example:

```text
TLS defaults: named groups [X25519MLKEM768, x25519, secp256r1, ...] (JDK default); protocols [TLSv1.3, TLSv1.2]; hybrid post-quantum key exchange: offered (X25519MLKEM768)
```

When no group with `MLKEM` in its name is present, the line is a **WARN** saying that hybrid key exchange is not offered. The gauge `eddi_tls_hybrid_kex_available` (see [Metrics](metrics.md)) is `1` or `0` accordingly. Both say what EDDI *offers*; a peer without the group still negotiates a classical one. `ImageTlsGroupsIT` fails the build if the image's default list stops starting with `X25519MLKEM768`.

#### Choosing the groups: `jdk.tls.namedGroups`

The JSSE system property `jdk.tls.namedGroups` **replaces** the default list, for the whole JVM: every client that leaves the groups at the JDK default, and the HTTP server when EDDI terminates TLS itself. Two profiles:

- **Default:** set nothing. The image offers `X25519MLKEM768` first, then the classical groups.
- **Strict:** no plain 256-bit curves, for deployments that follow the CNSA reading of the [third threat](#threat-model):

  ```text
  X25519MLKEM768,SecP384r1MLKEM1024,secp384r1,secp521r1,ffdhe3072,ffdhe4096
  ```

  The image's JSSE accepts `SecP384r1MLKEM1024` (it stays in the effective list; an unknown name is dropped). Every LLM provider and mail host in the table above connected with it. A peer that offers neither hybrid group nor P-384 or P-521 will fail the handshake. **PostgreSQL with its default settings is such a peer** (see the table above): set `ssl_groups` (PostgreSQL 18) or `ssl_ecdh_curve = 'secp384r1'` (before 18, not tested) on the server first, or EDDI cannot open a TLS connection to its database. Check the other endpoints you depend on (managed databases, MCP servers) before using it in production.

**Keep `X25519MLKEM768` first in any list.** Two traps, both silent apart from EDDI's startup WARN:

- A list without any supported hybrid group (`X25519MLKEM768`, or `SecP384r1MLKEM1024` where the image accepts it) switches post-quantum key exchange off; a list with only `SecP384r1MLKEM1024` keeps it, but drops the group every peer supports.
- A JDK that does not know a name drops it without an error. Oracle JDK 25.0.1 reduces the strict list to `secp384r1` alone.

The property must reach the `java` launcher. Pass it through `JDK_JAVA_OPTIONS`, not `JAVA_OPTS` or `JAVA_OPTS_APPEND`: the image's start script replaces those wholesale when an operator sets them, while the launcher reads `JDK_JAVA_OPTIONS` itself. The image already sets `JDK_JAVA_OPTIONS`, and a container environment variable replaces it, so restate the image's flags with yours:

```bash
docker run -e JDK_JAVA_OPTIONS="--add-modules=jdk.incubator.vector -XX:+ExitOnOutOfMemoryError -XX:-UseBASE64Intrinsics -Djdk.tls.namedGroups=X25519MLKEM768,SecP384r1MLKEM1024,secp384r1,secp521r1,ffdhe3072,ffdhe4096" labsai/eddi:<tag>
```

The startup log then shows `(jdk.tls.namedGroups=...)` instead of `(JDK default)`, and the JVM prints `NOTE: Picked up JDK_JAVA_OPTIONS: ...`. With the Helm chart, set `eddi.jvm.extraJdkJavaOptions` to the `-D...` part alone: the chart restates the image's flags and appends it.

#### TLS 1.3 only

Hybrid groups exist only in TLS 1.3, so a TLS 1.2 session is always classical. EDDI keeps 1.2 for compatibility by default. To refuse it:

- **Outbound clients that use the JDK defaults:** add `-Djdk.tls.client.protocols=TLSv1.3` to `JDK_JAVA_OPTIONS`. Verified for `java.net.http.HttpClient` from the image: the ClientHello then offers only TLS 1.3, and a TLS 1.2-only server is refused.
- **Mail (IMAP, SMTP):** the mail connector sets its protocols itself, so the JVM property does not reach it. Set `eddi.email.tls13-only=true` (see [Configuration Reference](configuration-reference.md)).
- **Inbound:** at the proxy, for example nginx `ssl_protocols TLSv1.3;`.

#### Certificates: what EDDI cannot fix

Key-exchange settings protect the secrecy of a session. They do nothing for **authentication**, which rests on the certificate each side presents, and a classical break of P-256 would let an attacker impersonate a server whose certificate uses it.

- **Outbound**, the certificate chain is the peer's choice; EDDI verifies it but cannot change it. For example, `api.openai.com` presented an ECDSA P-256 certificate on 2026-12-05.
- **Inbound**, the certificate is the operator's: the proxy's or load balancer's, or `quarkus.http.ssl*` when EDDI terminates TLS itself. See [operator guidance](#operator-guidance).

## Operator guidance

What to change in a deployment now, in order of urgency. TLS has the most weight because recorded traffic stays exposed.

1. **Inbound TLS: terminate at a proxy or load balancer that offers `X25519MLKEM768` and TLS 1.3.** This is the recommended deployment ([Security → TLS Requirements](security.md#tls-requirements)), and the proxy, not EDDI, decides what browsers and API clients get. Proxies built on OpenSSL 3.5 or later, or on BoringSSL, support it. Check the public endpoint with OpenSSL 3.5 or later:

   ```bash
   openssl s_client -connect eddi.example.com:443 -groups X25519MLKEM768 -brief </dev/null
   ```

   A proxy that supports it prints `Negotiated TLS1.3 group: X25519MLKEM768`; one that does not refuses the handshake. In nginx the setting is `ssl_ecdh_curve X25519MLKEM768:X25519:secp384r1;`, which needs OpenSSL 3.5: nginx on Ubuntu 22.04 (OpenSSL 3.0.2) and 24.04 (OpenSSL 3.0.13) refuses it at `nginx -t`, Ubuntu 26.04 (OpenSSL 3.5.5) accepts it. The GCP provisioner (`gcp/provision-vm.sh`) runs Ubuntu 22.04, so the setting is there, commented out.
2. **Outbound TLS: run the published image**, whose JDK offers the hybrid group, and check the startup line or `eddi_tls_hybrid_kex_available` after every upgrade. Set the [strict profile](#choosing-the-groups-jdktlsnamedgroups) only after checking your endpoints with it.
3. **Certificates EDDI presents or is given** — the ingress certificate, an S/MIME signing certificate, NATS mutual TLS, `quarkus.http.ssl*`: prefer RSA-3072 or P-384 over P-256 and RSA-2048, and ML-DSA where the software on both ends supports it.
4. **OIDC:** the identity provider chooses the token signature algorithm. In Keycloak, give the realm an RS256 key of at least 3072 bits, or ES384, rather than ES256.
5. **Agent signing:** know which agents sign (`security.signInterAgentMessages`). Give them an ML-DSA key and **supersede** the Ed25519 key rather than revoke it: revocation tells every verifier that everything the key ever signed is suspect, including years of honest audit entries. See [Agent Signing](agent-signing.md). Revoke only a key you believe was compromised.

### OAuth client assertions

A connection that authenticates with a certificate (`private_key_jwt`, for example Microsoft Graph mail, SharePoint and Teams through an Entra app) signs a short JWT for every token request. EDDI signs it with RS256 by default, or with PS256 when the connection sets `oauth.clientAssertionAlgorithm` (see [Connections](connections.md#an-app-that-authenticates-with-a-certificate-private_key_jwt)). Both are RSA signatures. **This hop is not post-quantum safe, and EDDI cannot make it so on its own**, because the token endpoint decides which algorithms it accepts.

**Status checked on 2026-12-07:**

- ML-DSA has JOSE algorithm names: RFC 9964 (May 2026) registers `ML-DSA-44`, `ML-DSA-65` and `ML-DSA-87` in the [IANA JOSE registry](https://www.iana.org/assignments/jose/jose.xhtml) (last updated 2026-11-16), each as "Optional".
- Microsoft Entra's [certificate-credentials page](https://learn.microsoft.com/en-us/entra/identity-platform/certificate-credentials) (updated 2026-12-05) names only `PS256`, with `x5t#S256`, and does not mention ML-DSA or post-quantum certificates. No Microsoft page we found says Entra accepts an ML-DSA client assertion.
- Google issues service-account keys as RSA-2048 by default; its key API lists no larger size.

**What the threat is here, and what it is not:**

- **Harvest-now-forge-later does not apply to the assertion.** An assertion is valid for five minutes, carries a fresh `jti` and is never reused: EDDI signs a new one for every token request. A recording of it is useless once it expires, so a future quantum computer gains nothing by breaking an old one.
- **Harvest-now-decrypt-later applies to the TLS connection** to the token endpoint (for example `login.microsoftonline.com`). The access token that comes back travels over it, and a recorded session could later be decrypted if its key exchange was classical. The token request goes through `java.net.http.HttpClient`, which offers `X25519MLKEM768` from the production image; whether Microsoft's or Google's token endpoint chooses it has not been checked (the [TLS key exchange](#tls-key-exchange) table lists the hosts that were). That is a TLS question, not a question about the signature.
- **A future live forgery** is the real signature risk. Someone with a working quantum computer could derive the RSA private key from the public certificate registered at the identity provider and mint assertions for the app. The defence is the same as for every RSA credential: move to a post-quantum algorithm once the provider accepts one, and rotate the certificate.

**What EDDI does now:**

- Short-lived assertions (five minutes), a unique `jti`, and a fresh assertion for every request.
- `x5t#S256` (SHA-256) is the default thumbprint header; the SHA-1 `x5t` is offered only for providers that know nothing else.
- The algorithm is a closed list in code (`ClientAssertionAlgorithm`) that the signer dispatches on with an exhaustive `switch`, and the stored value is a plain string. Adding `ML-DSA-65` once a provider accepts it is a new member, a new case, and a signing key type `SigningKey` can read; stored connections need no migration.
- PS256 is not more quantum-resistant than RS256. It is offered because Entra's documentation names it, and because RSASSA-PSS has a security proof that PKCS#1 v1.5 lacks.

## Roadmap

EDDI's post-quantum work is aimed at these outcomes:

1. **A maintained inventory.** This page, together with `CryptoInventoryTest`.
2. **Crypto-agile agent signing.** Done: agent keys can use ML-DSA-65 or ML-DSA-87. A key that is replaced can be **superseded** rather than revoked, so what it signed honestly stays verifiable. A *minimum algorithm* policy stops an attacker who can forge Ed25519 from downgrading a migrated agent: members that verify peers refuse live traffic below the floor, while `/auditstore/verify` reports older audit signatures below it as a legacy algorithm rather than as invalid, so raising the floor does not turn an honest ledger red. New keys are ML-DSA-65 by default; existing keys are never rotated automatically. See [Agent Signing](agent-signing.md).
3. **Audit checkpoints signed with a post-quantum key.** Done and off by default ([Audit Ledger → Checkpoints](audit-ledger.md#checkpoints)), with publication of each checkpoint to a log pipeline or a webhook outside the deployment and a single-file offline verifier; a transparency-log sink is still open. Periodic checkpoints sign a Merkle root of publicly recomputable digests of the entries, agent signatures included, with a post-quantum key. With roots published, an auditor can check offline, with a public key pinned out of band, that the checkpoint's root is authentic, which the symmetric HMAC alone does not allow. The leaf commits to an entry's HMAC, not to its content: checking that an entry's content is the one that was covered still needs the ledger's HMAC key, or a separate public commitment to the content. They are also the step that preserves evidence: a checkpoint made before Ed25519 is broken proves which entries and agent signatures existed at that time, provided its date is independently established: the date inside a checkpoint is the signing node's clock, which a node that controls it can set back, so keep an independently dated copy of each published root (a log pipeline or the webhook receiver gives one). Every checkpoint that does not exist when a break is announced is evidence lost.
4. **TLS visibility.** Done: EDDI logs its TLS named groups at startup, warns when no hybrid post-quantum group is offered, and exports `eddi_tls_hybrid_kex_available` ([TLS key exchange](#tls-key-exchange)).

The ledger's HMAC canonical forms are frozen and will not change as part of this work. Existing configurations and stored data will keep verifying exactly as before.

## See Also

- [Security](security.md): authentication, SSRF protection, TLS requirements
- [Secrets Vault](secrets-vault.md): envelope encryption and key rotation
- [Audit Ledger](audit-ledger.md): HMAC signing, key rotation, verification
- [Group Conversations](group-conversations.md): signed inter-agent messages
