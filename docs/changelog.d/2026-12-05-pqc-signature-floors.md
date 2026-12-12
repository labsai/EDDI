## 🔐 feat(crypto): signature floors and visibility for third-party signatures, PQ-4 (2026-12-05)

**Repo:** EDDI (`feat/pqc-signature-floors`)

### What changed and why

Step PQ-4 of the post-quantum readiness plan: the signatures whose algorithm a third party chooses (an identity provider, a sending domain, an operator's certificate or key). EDDI cannot replace those algorithms; it can report them, and refuse them where the operator asks. Every new restriction is configurable, and every default keeps today's behaviour.

- **S/MIME (PQ-4b).** The signing digest now follows the key: `SHA384withECDSA` for P-384, `SHA512withECDSA` for P-521 (P-384 with SHA-256 is not CNSA); RSA and P-256 stay `SHA256withRSA` / `SHA256withECDSA`. The certificate check reports the key (`Result.key()`: family, size, curve), and a usable certificate on P-256 or RSA below 3072 bits saves with the new warning `email.smime-weak-key`. New field `emailControl.smime.minimumKey`: `"any"` (default, everything accepted before) or `"strong"` (RSA ≥ 3072, P-384, P-521); below it the certificate is unusable (`key-strength`), so `sign: true` sends unsigned and `sign: "required"` holds the mail. Strict on write; an unknown stored value reads as `"strong"`, so a floor is never silently dropped. An RSASSA-PSS or EdDSA certificate is now refused by the check itself (`key-type`), not only when the first signature fails. The key-match probe uses the same paired algorithm, which keeps the two new strings visible to `CryptoInventoryTest`.
- **JWT assertions (PQ-4b).** `SigningKey` reports its RSA size; `OAuthTokenClient` logs a WARN once per connection and key size below 3072 bits. New `eddi.connections.jwt.min-rsa-bits` (default 2048) refuses shorter keys at use; a value below 2048 cannot lower the existing floor. The key lives in the vault, so the check runs when the token is requested, not when the connection is saved.
- **DKIM (PQ-4a).** `DkimResult` records the algorithm EDDI checked (`keyAlgorithm`, its own spelling, never the sender's `a=` text) and the published key's size (`keyBits`). `SenderAuthenticator` counts `eddi.email.dkim.signatures{algorithm, key_bits, outcome}` with bucketed sizes (RSA keys refused for their size are counted too, `<1024` or `4096+`, `outcome="fail"`); a panel on the Full Metrics Reference dashboard shows it. Nothing is refused.
- **OIDC (PQ-4a).** [`security.md`](../security.md#token-signature-algorithm) documents `quarkus.oidc.token.signature-algorithm`, verified against quarkus-oidc 3.40.1.2: a single algorithm (`RS256` … `ES512`, `EDDSA`), not a list, and no constraint on key size. No startup warning about weak JWKS keys: the key set quarkus-oidc loads is held in a private inner class, and a second fetch from EDDI would run with other TLS and proxy settings than quarkus-oidc's. The page gives a manual `curl | jq` check instead.
- **Inventory.** [`cryptography.md`](../cryptography.md): the DKIM, S/MIME and OIDC rows updated, a row for OAuth JWT assertions added; `CryptoInventoryTest.ALLOWED` gains `SHA384withECDSA` and `SHA512withECDSA`.

**Files:** [`SmimeCertificateCheck.java`](../../src/main/java/ai/labs/eddi/engine/mail/SmimeCertificateCheck.java), [`SmimeSigner.java`](../../src/main/java/ai/labs/eddi/engine/mail/SmimeSigner.java), [`EmailControl.java`](../../src/main/java/ai/labs/eddi/configs/channels/model/EmailControl.java), [`EmailChannelSettings.java`](../../src/main/java/ai/labs/eddi/configs/channels/model/EmailChannelSettings.java), [`EmailSmimeSigning.java`](../../src/main/java/ai/labs/eddi/integrations/email/EmailSmimeSigning.java), [`EmailChannelSupport.java`](../../src/main/java/ai/labs/eddi/integrations/email/EmailChannelSupport.java), [`SigningKey.java`](../../src/main/java/ai/labs/eddi/connections/oauth/SigningKey.java), [`OAuthTokenClient.java`](../../src/main/java/ai/labs/eddi/connections/oauth/OAuthTokenClient.java), [`DkimResult.java`](../../src/main/java/ai/labs/eddi/engine/mail/DkimResult.java), [`DkimVerifier.java`](../../src/main/java/ai/labs/eddi/engine/mail/DkimVerifier.java), [`SenderAuthenticator.java`](../../src/main/java/ai/labs/eddi/engine/mail/SenderAuthenticator.java), [`McpAdminTools.java`](../../src/main/java/ai/labs/eddi/engine/mcp/McpAdminTools.java) (tool description), docs: [`cryptography.md`](../cryptography.md), [`security.md`](../security.md), [`email-integration.md`](../email-integration.md), [`metrics.md`](../metrics.md), [`configuration-reference.md`](../configuration-reference.md).

### Design decisions

- `engine/mail` stays free of `configs` imports: the certificate check takes a `requireStrongKey` flag, and the email integration maps `minimumKey` onto it.
- A certificate below `minimumKey` is "unusable" like an expired one rather than a new state, so the save check, the per-message check and the daily monitor all follow without new code paths.
- The DKIM counter lives in `SenderAuthenticator`, beside `eddi.email.auth`, so `DkimVerifier` stays constructible without a registry.
- The Platform Operator prompt is unchanged: it does not cover S/MIME or connection key handling today, and the new fields are on the docs pages it reads.

### What's next

PQ-2/3 (TLS and the threat-model text), PQ-5 (crypto-agile agent signing) and PQ-6 (audit checkpoints) run on other branches. A configurable refusal of `ed25519-sha256` DKIM stays a plan trigger, not a default.

```decision-log
| 2026-12-05 | PQ-4: third-party signature algorithms are reported and floored only where the operator opts in (`emailControl.smime.minimumKey`, `eddi.connections.jwt.min-rsa-bits`); defaults keep today's behaviour | NSA advisory 2026-12-01 and the PQC plan's §3.3 | Refusing P-256/RSA-2048 or Ed25519 DKIM by default (breaks working integrations, drops legitimate mail); a startup JWKS fetch for an OIDC weak-key warning (would need quarkus-oidc internals or a second fetch with different TLS settings) |
```
