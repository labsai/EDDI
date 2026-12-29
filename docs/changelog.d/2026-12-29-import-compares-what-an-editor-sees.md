## Import, upgrade and patch compare configurations as a redacted read shows them (2026-12-29)

**Repo:** EDDI. **Branch:** `fix/import-compares-what-an-editor-sees`.

Where an upgrade, its preview, a JSON Patch or the provider check compares a document with the stored one, the outcome now depends only on what the caller can read. A stored plaintext credential takes no part in it.

### What changed

- **Preview and upgrade** (`StructuralMatcher`, `UpgradeExecutor`): a source that brings a plaintext credential of its own is always a change and is written. An export has placeholders there, so an unchanged one is still a `SKIP`.
- **Which list element or workflow step belongs to which** (`ScrubbedSecrets`, `WorkflowOnTarget`) is decided on the redacted form of both sides: two plaintext credentials at the same place count as the same text. A value that a redacted read hides no longer identifies an element.
- **Destinations** (`CredentialDestinations`, also for `ConfigJsonPatcher`): a destination whose host cannot be read on its own, such as a `jdbc:` connection string, counts as changed when the caller writes a plaintext credential into it. A URL with a readable host is compared by its origin, as before. A connection string the caller does not touch, or that an export carries with a placeholder, keeps its credential.
- **Restricted LLM providers** (`LlmProviderAuthorPolicy`): the carry-over check looks at the redacted form of both versions. Whoever may edit such a configuration may therefore replace a plaintext credential in it by another one. The provider, model, region, endpoint and every `${vault:…}` reference are still held to the stored version.

### Design decisions

- An own credential in the source is reported as a change rather than as equal: reported as equal, a new key in the archive would silently not be written.
- The same rules apply to administrators. The only difference they can notice is one more version when an archive holds the very key that is stored.

**Files:** [`ScrubbedSecrets.java`](../../src/main/java/ai/labs/eddi/backup/impl/ScrubbedSecrets.java), [`WorkflowOnTarget.java`](../../src/main/java/ai/labs/eddi/backup/impl/WorkflowOnTarget.java), [`StructuralMatcher.java`](../../src/main/java/ai/labs/eddi/backup/impl/StructuralMatcher.java), [`UpgradeExecutor.java`](../../src/main/java/ai/labs/eddi/backup/impl/UpgradeExecutor.java), [`CredentialDestinations.java`](../../src/main/java/ai/labs/eddi/secrets/sanitize/CredentialDestinations.java), [`ConfigJsonPatcher.java`](../../src/main/java/ai/labs/eddi/configs/patch/ConfigJsonPatcher.java), [`LlmProviderAuthorPolicy.java`](../../src/main/java/ai/labs/eddi/engine/security/LlmProviderAuthorPolicy.java)
