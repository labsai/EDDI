## Saving a group compares consolidation parameters as a redacted read shows them (2026-12-29)

**Repo:** EDDI. **Branch:** `fix/group-save-compares-redacted-view`.

Saving a group checks `lessonConfig.consolidation.parameters` for new plaintext credentials and `${connection:…}` references, and carries over what the stored version already had. That comparison now looks at the redacted form of both versions, so the outcome follows from the request and from what a redacted read of the group shows.

### What changed

- **Carry-over** (`AgentGroupStore`, `ServiceJudgeValidation`): a parameter is carried over when the redacted read shows the same thing under its key in the sent and in the stored version. A plaintext credential counts as one whatever its value, so where one is already stored, a save may keep it or replace it with another.
- **Still refused:** a plaintext credential under a key that holds none in the stored version or holds a reference there, any plaintext credential on create, and a value with a `${connection:…}` reference that the redacted read does not show whole and unchanged. That includes a value mixing a credential and such a reference, such as a URL with a password, which model parameters never accept.
- **Redaction marker:** a value that carries the marker is never treated as carried over. The REST and MCP saves refuse such a document before this check, as before.

### Design decisions

- The whole group is redacted for the comparison, not the parameter map alone: some rules, such as the one for `accessKey` and `subscriptionKey`, apply by the full path.
- The same rule applies to administrators.
- A group sent back with the redaction marker is still answered with `400`, and nothing is written. The store does not fill in the stored credential.

**Files:** [`AgentGroupStore.java`](../../src/main/java/ai/labs/eddi/configs/groups/mongo/AgentGroupStore.java), [`ServiceJudgeValidation.java`](../../src/main/java/ai/labs/eddi/configs/groups/validation/ServiceJudgeValidation.java), [`security.md`](../security.md)
