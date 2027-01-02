# Audit Ledger

> **Status:** Available since v6.0.0
> **EU AI Act:** Articles 12/19 — record-keeping and automatically generated logs

The Audit Ledger provides a **write-once, append-only** trail of every lifecycle task execution. It captures what data each task read, what it produced, LLM-specific details (compiled prompts, model responses, token usage), tool calls, actions, costs, and timing — signed with HMAC-SHA256 for tamper detection when a signing key is configured (off until one is). It also records every administrative REST action (see [Administrative actions](#administrative-actions)) and the GDPR operations.

**What is not in it.** Reads are not recorded — neither REST `GET`s nor MCP reads. Conversation traffic is recorded per pipeline task, not per HTTP request.

## Overview

Every time a conversation turn is processed, each lifecycle task (parser, behavior rules, HTTP calls, LangChain, output, etc.) generates an audit entry. These entries are:

1. **Scrubbed** — secrets are redacted (API keys, bearer tokens); vault references are left legible
2. **Signed** — HMAC-SHA256 computed over all fields for tamper detection
3. **Batched** — queued in-memory and flushed to the database every few seconds
4. **Immutable** — stored in a write-once collection with no delete operation and no update except the two a GDPR erasure performs (see [GDPR erasure](#gdpr-erasure-redaction-not-deletion))

## Configuration

| Property                            | Default | Description                                                 |
| ----------------------------------- | ------- | ----------------------------------------------------------- |
| `eddi.audit.enabled`                | `true`  | Enable/disable the audit ledger                             |
| `eddi.audit.flush-interval-seconds` | `3`     | How often to flush queued entries to the database           |
| `eddi.audit.max-queue-size`         | `100000` | Bound on the in-memory queue. Entries arriving past the bound are **dropped** and counted on `eddi_audit_entries_dropped_total` — only the flush-retry path dead-letters |
| `eddi.audit.dead-letter-path`       | `/opt/eddi/data/eddi-audit-deadletter.jsonl` | File-based dead-letter log, used when NATS is unavailable |
| `eddi.audit.erasure-mode`           | `redact` | What a GDPR erasure does to the user's rows: `redact` (pseudonymise the user id **and** replace the recorded content) or `pseudonymize` (the user id only — prompts, responses and tool calls are kept; only for a legal hold that requires the content). An unknown value means `redact` |
| `eddi.audit.admin-actions.enabled`  | `true`  | Record administrative REST actions — see [Administrative actions](#administrative-actions) |
| `EDDI_VAULT_MASTER_KEY`             | (none)  | Vault master key — also used to derive the HMAC signing key |
| `eddi.audit.hmac-key` (`EDDI_AUDIT_HMAC_KEY`) | (none) | A signing secret for the ledger alone; rotating the vault master key never touches it. See [HMAC Integrity](#hmac-integrity) |
| `eddi.audit.hmac-previous-keys`     | (none)  | Retired signing keys still accepted for verification |
| `eddi.audit.agent-signing-enabled`  | `true`  | Let agents sign their own entries (`agentSignature`). An agent signs only when the version that produced the entry has `security.signInterAgentMessages` on and a signing key; see [Agent signatures](#agent-signatures) |
| `eddi.audit.verify.recover-legacy`  | `true`  | Let verification reconstruct the timestamp precision of pre-v4 rows |
| `eddi.audit.verify.recover-legacy-max-rows` | `500` | Cap on how many rows one verification may try to recover |
| `eddi.compliance.audit-signing-required` | `false` | `true` makes a missing signing key a startup failure |
| `eddi.audit.checkpoints.enabled`    | `false` | Sign a Merkle root over the ledger's new entries on a schedule, with a post-quantum key. This and the other `eddi.audit.checkpoints.*` settings are described under [Checkpoints](#checkpoints) |

> **Note:** If neither `EDDI_VAULT_MASTER_KEY` nor `eddi.audit.hmac-key` is set, audit entries are stored without HMAC integrity hashes. The ledger logs an INFO line that signing is disabled, and the compliance startup checks log a warning (or refuse to start with `eddi.compliance.audit-signing-required=true`).

## Audit Entry Structure

Each audit entry captures:

| Field            | Type    | Description                                                |
| ---------------- | ------- | ---------------------------------------------------------- |
| `id`             | UUID    | Auto-generated unique identifier                           |
| `conversationId` | String  | Conversation this entry belongs to                         |
| `agentId`        | String  | Agent identifier                                           |
| `agentVersion`   | Integer | Agent version                                              |
| `userId`         | String  | User identifier                                            |
| `environment`    | String  | Deployment environment (e.g., `production`)                |
| `stepIndex`      | int     | 0-based step position in the conversation                  |
| `taskId`         | String  | Lifecycle task ID (e.g., `ai.labs.parser`)                 |
| `taskType`       | String  | Task type (e.g., `expressions`, `langchain`)               |
| `taskIndex`      | int     | 0-based task position in the pipeline                      |
| `durationMs`     | long    | Task execution time in milliseconds                        |
| `input`          | Map     | Data read by the task (user input, actions)                |
| `output`         | Map     | Data written by the task (output text, tool results); for an LLM task whose [guardrails](guardrails.md) fired, `guardrails` — a list of `{phase, type, action, reason, retryCount, taskId}`; `reason` is `guardrail_error` when the guardrail itself failed (action `block` when it failed closed, `warn` when open), or `classifier_unavailable` / `classifier_unparseable` when a `classifier` guardrail could not decide; a guardrail model's cost is part of `audit:cost` |
| `llmDetail`      | Map     | LLM-specific: compiled prompt, model response, token usage |
| `toolCalls`      | Map     | Tool execution: name, args, result, cost                   |
| `actions`        | List    | Actions emitted by this task                               |
| `cost`           | double  | Monetary cost of this step                                 |
| `timestamp`      | Instant | When the task completed                                    |
| `hmac`           | String  | HMAC-SHA256 integrity hash                                 |
| `agentSignature` | String  | The agent's signature over `hmac` (Ed25519 or ML-DSA, the algorithm of the key that signs), as `v<keyVersion>:<Base64>` (plain Base64 on entries written by 6.7.0 and earlier); null when the agent does not sign. See [Agent signatures](#agent-signatures) |
| `sequence`       | long    | 0-based, gap-free position within the conversation; part of the signed payload |

A task that runs because a human approved a plan records which one: every task a HITL resume runs carries `input.hitlPlanHash`, the [plan hash](hitl.md#plan-binding-planhash) the resume was admitted against, and an approved tool call's `hitl_approved` trace entry carries it as `planHash`. The decision itself is the `hitl.approval` entry, whose `output` has the same `planHash` and the `planBinding` it was decided under ([HITL Review & Audit](hitl-review-and-audit.md#top-level-fields-auditentryoutput)). Together they join a decision to what it let run.

HITL oversight writes `hitl.sample.review`, `autonomy.promotion`, `autonomy.revert`, `autonomy.recommendation.dismissed`, `autonomy.demotion` and `autonomy.suspension.lifted` entries (`taskType: hitl`); approval analytics reads a projection of the `hitl.approval` entries, never the ledger itself — see [HITL Oversight](hitl-oversight.md#audit-ledger-entries).

### The ledger is the only copy of the prompt and the response

While a turn runs, `LlmTask` keeps the compiled prompt (`audit:compiled_prompt`) and the model response (`audit:model_response`) on the conversation step, because `LifecycleManager` builds the entry from them. When the turn ends and the ledger has **accepted every entry** of the turn, both keys are removed from the step before the conversation is stored. A conversation document therefore does not repeat them: on a measured 20-step conversation the compiled prompt alone was a fifth of the document, and every read and write of the conversation paid for it.

- **Read them from the ledger** — `GET /auditstore/{conversationId}`, `llmDetail.compiledPrompt` and `llmDetail.modelResponse` of the entry for that `stepIndex`. Nothing in the Manager, the Chat UI, the MCP tools or the GDPR export reads these two keys from conversation memory.
- **Kept when the ledger did not take them** — a full queue (`eddi_audit_entries_dropped_total`) or a submit that throws leaves the keys in the stored step, so the evidence is not lost silently.
- **Kept while a turn is paused** for human approval (`AWAITING_HUMAN`); the resume that completes the turn releases them.
- **Not affected** — conversations stored before this change keep what they hold; `audit:tool_calls`, `audit:token_usage`, `audit:cost`, `audit:model_name` and the guardrail records stay on the step (agent tests, cost metering and the history replay read them); with `eddi.audit.enabled=false` the keys are never written and nothing changes.

## REST API

The audit ledger exposes a **read-only** REST API. No create, update, or delete endpoints exist.

### Get Audit Trail by Conversation

```
GET /auditstore/{conversationId}?skip=0&limit=100
```

Returns audit entries for a conversation, newest first. On this and the other entry-listing endpoints (not the verification endpoints below, which have their own default and ceiling) `limit` defaults to `100` and is capped at `1000`; a non-positive value falls back to the default.

### Get Audit Trail by Agent

```
GET /auditstore/agent/{agentId}?agentVersion=1&skip=0&limit=100
```

Returns audit entries for an agent. The `agentVersion` parameter is optional.

### List Administrative Actions

```
GET /auditstore/admin-actions?actor=admin-ann&skip=0&limit=100
```

Returns the [administrative-action records](#administrative-actions), newest first — who changed, deployed, imported, erased or refused what. `actor` (optional) narrows the list to one principal. `limit` defaults to `100`, at most `1000`.

### List Team Library Records

```
GET /auditstore/document-library?actor=ann&skip=0&limit=100
GET /auditstore/document-library?document={storageRef}
GET /auditstore/document-library?documentId={documentId}
```

Returns the [team library records](#team-library-records), newest first: who added, opened, searched, downloaded, shared, removed, restored or moved a team document, and who changed a team's library settings. Administrators only (`eddi-admin`), like the rest of this API. The filters are optional and combine; `limit` defaults to `100`, at most `1000`.

- **Everything one person did in the team libraries:** `actor` with their user id (after an erasure, with the pseudonym their records then carry).
- **Everything that happened to one document:** `document` with its storage reference, the `ref` the library lists it with. The records do not hold the reference, only a digest of it; the server computes that digest, so nobody has to. The query works for a document that has since been removed, moved or deleted.
- **From one record to the others of the same document:** `documentId` with the value in that record's `output.documentId`. Anything but 32 hexadecimal digits is refused with `400`, and so are a `document` and a `documentId` that name two documents.

A search and a settings change name no document, so a document filter leaves them out. An erasure removes the `output` of the erased person's records, with it `team` and `documentId`: those records keep their action, time and pseudonym, but a document filter no longer finds them. A record that a document filter returns can be checked with [the verification below](#verify-records-without-a-conversation).

### Get Entry Count

```
GET /auditstore/{conversationId}/count
```

Returns the total number of audit entries for a conversation.

### Verify a Conversation's Integrity

```
GET /auditstore/verify/{conversationId}?skip=0&limit=1000
```

Recomputes every entry's HMAC, checks the [agent signature](#agent-signatures) of an entry that carries one, and checks the per-conversation `sequence` for gaps. `limit` defaults to `1000` with a hard ceiling of `10000`; a non-positive value falls back to the default rather than meaning "unbounded". A non-zero `skip` makes the chain check report the range's own continuity only — the run can then not be anchored at sequence 0, so a deleted *first* entry is invisible on a paginated sweep.

A window that also holds unsequenced rows is no longer simply `UNAVAILABLE`: a hole between its sequenced rows still proves a deletion and is reported `BROKEN`; only a window without such a hole is `UNAVAILABLE`, since its start cannot be anchored. With signing on, a position counts as present only when its row is signed by a form that covers the sequence (v3 and later) — a v1/v2 row's sequence is not signed and could be rewritten to close a hole. What the chain still cannot show is the deletion of the **newest** entries of a conversation, or of its whole trail: nothing outside the trail records where it ended.

**Per-entry verdicts:** `VALID` (HMAC matches); `VALID_RECOVERED` (a pre-v4 row that verified once its timestamp precision was reconstructed, as strong as `VALID`); `INVALID` (altered, or signed with another key); `UNSIGNED` (no HMAC, written while no key was configured); `SIGNATURE_REMOVED` (no HMAC, although the deployment was already signing: see below); `SIGNING_DISABLED` (this deployment has no key, so nothing can be checked); `UNKNOWN_KEY` (names a recorded HMAC key the deployment no longer holds; treat as unverified); `AGENT_SIGNATURE_INVALID` (the HMAC matches, but the [agent signature](#agent-signatures) does not verify, so the signature was altered or forged). `UNKNOWN_KEY`, `AGENT_SIGNATURE_INVALID` and `SIGNATURE_REMOVED` count towards `invalid`, and so towards `tamperingSuspected`. Three more verdicts mean the HMAC matches, but the agent signature cannot vouch for the entry: `AGENT_SIGNATURE_MISSING`, `AGENT_KEY_REVOKED` and `AGENT_KEY_UNAVAILABLE` (see [Agent signatures](#agent-signatures)). They are counted in `agentSignatureUnproven`. One more, `AGENT_KEY_LEGACY`, means the HMAC matches and the agent signature verifies, under a key the agent has superseded since or one below the minimum signature algorithm now in force. It is counted in `agentSignatureLegacy`, is listed in `problems` so the entries can be told apart, and neither stops the sweep from being intact nor raises `tamperingSuspected`. A matching HMAC shows the row was not changed by anyone *without* the audit HMAC key, except for an untagged v1 row: its canonical form does not distinguish some different maps, so a writer without the key can substitute such a map and keep the HMAC, and the agent signature, which covers only that HMAC, does not detect it either (see [Canonical form versioning](#canonical-form-versioning)). Whoever holds that key can rewrite a row, recompute its HMAC and drop its agent signature, which is what [What it adds](#agent-signatures) weighs. These three count towards `agentSignatureUnproven`, not `invalid`: they make the report not `intact` but do not by themselves set `tamperingSuspected`. The same report still sets it when another entry counts towards `invalid` or the chain is `BROKEN`.

**When a missing signature counts as tampering.** The first start that signs records the moment in the vault (`audit-signing-since`, never moved afterwards). An entry without an HMAC is `SIGNATURE_REMOVED` when its timestamp is later than that, or when an entry with a lower sequence number in the same conversation is signed. That entry does not have to be in the range you verify: when the range does not decide, the store is asked for the first signed entry of the conversation. Entries from before signing began stay `UNSIGNED`, also after a GDPR erasure redacted them. Three things to know:

- An entry written by a node that ran **without** the signing key while others had it is reported the same way. Give every node the same `EDDI_VAULT_MASTER_KEY` or `eddi.audit.hmac-key`; if they had it, treat the entry as altered.
- The same holds when the **whole deployment** ran without its key for a time after it had signed before. Its entries from that time stay `SIGNATURE_REMOVED` after the key is back, because they cannot be told apart from entries whose signature was removed. You recognise such a period by its shape: all entries of one time span are affected, in every conversation, and the span matches the server log or the deployment history (a start without the key, and a later start with it). Entries outside that span, or single ones within a span where others are signed, are not explained by it.
- Someone who can write to the database can also change the timestamp. When the signatures of a conversation's first entries, up to all of them, are removed and the timestamps of those entries are moved to before signing began, or when its newest entries are deleted, the ledger alone cannot tell. Only [checkpoints](#checkpoints) published outside the deployment show it.

**Chain verdicts:** `INTACT` (gap-free), `BROKEN` (a missing sequence number not explained by the ledger's own drops), `INCOMPLETE` (every gap was recorded as never persisted), `UNAVAILABLE` (no sequence to check), `NOT_APPLICABLE` (agent-scoped sweeps).

### Verify an Agent's Integrity

```
GET /auditstore/verify/agent/{agentId}?agentVersion=1&skip=0&limit=1000
```

Same per-entry check, HMAC and agent signature, across all of an agent's conversations. Because the sweep spans many conversations, the chain verdict is `NOT_APPLICABLE`. The `agentVersion` parameter is optional; the `skip`/`limit` semantics are those of the conversation sweep.

### Verify Records Without a Conversation

```
GET /auditstore/verify/document-library?actor=ann&document={storageRef}&skip=0&limit=1000
GET /auditstore/verify/admin-actions?actor=admin-ann&skip=0&limit=1000
```

The same per-entry check for the [team library records](#team-library-records) and the [administrative actions](#administrative-actions), which belong to no conversation and no agent. Each takes the filters of its listing (`documentId` too) and answers the same report with the scope `task`. These records take no chain position, so the chain verdict is `NOT_APPLICABLE`: a changed record is reported `INVALID`, a deleted one is not noticed here. A [checkpoint](#checkpoints) written while it existed does notice.

## HMAC Integrity

When the vault master key or `eddi.audit.hmac-key` is configured, each audit entry is signed with HMAC-SHA256:

1. A **signing key** is derived using PBKDF2 with a distinct salt (`eddi-audit-hmac-v1`, 600K iterations), so an audit key never doubles as the vault's KEK. Which secret it is derived from is described under [Signing keys and rotation](#signing-keys-and-rotation).
2. A **canonical string** is built from all entry fields (excluding the HMAC itself), with map keys sorted alphabetically for deterministic output. Nested maps and lists are canonicalized recursively.
3. The HMAC is computed and stored as `v5:<key id>:<64 hex chars>`. The v5 canonical form signs the user identifier as a keyed identity token rather than verbatim (so a GDPR pseudonymisation does not invalidate the signature it had), includes the per-conversation `sequence`, signs the timestamp as epoch milliseconds, and names the key that signed it.

### Agent signatures

The HMAC proves the deployment wrote an entry. An agent with its own signing key also signs the entries it produces, so an entry can show which agent's key vouched for it.

- **Who signs.** The agent version that produced the entry decides: it signs when it has `security.signInterAgentMessages` on and declares a key in `identity`. That is the setting whose save checks the key works (see [architecture.md](architecture.md#cryptographic-agent-identity) for provisioning). `eddi.audit.agent-signing-enabled=false` turns agent signing off for the whole deployment.
- **Only a deployed version signs.** The producing version is the one the conversation runs. Generating a key and turning signing on each write a *new* agent version, so audit entries are signed only once a version that declares the key and has the flag on is deployed and conversations run on it. Group-conversation messages differ: they are signed from the agent's newest stored version at once.
- **With which key.** The version's newest key, and only while that key is usable at the entry's own timestamp: not revoked, and inside its `validFromMs`/`validUntilMs` window. The timestamp is the ledger's, covered by the HMAC. Each new signature is checked against the public key the version declares before it is stored; a version saved before keys were engine-owned can declare a hand-typed key its vault entry does not match, and such an entry is left unsigned and an ERROR is logged.
- **What is signed.** Only entries that carry an HMAC are signed. The signature is over the bytes `eddi-audit-entry:` followed by the entry's `hmac`, so it covers everything the HMAC covers. Its algorithm is the one of the key that signs: Ed25519, ML-DSA-65 or ML-DSA-87 (see [Agent Signing Keys → Algorithms](agent-signing.md#algorithms)). The stored form is the same for all three; an ML-DSA signature is 4,412 or 6,172 Base64 characters where an Ed25519 one is 88. Without an HMAC key nothing is signed, because a signature over an entry id would say nothing about the content.
- **Stored form.** `agentSignature` holds `v<keyVersion>:<Base64 signature>`, for example `v2:MEUCIQ…`. The key version is part of the value, so it is stored, redacted and dead-lettered together with the signature. Rewriting the version names another key, and the signature then fails.
- **Which key verifies.** `/auditstore/verify` accepts exactly what the ledger writes: a signature by the key the entry's own agent version (`agentVersion`) signs with, usable at the entry's timestamp. Agent versions are never edited in place, so changing the agent or replacing its key later cannot make an old entry verify against a different key. A rotation adds a key and keeps the old ones, so entries signed before it still verify.
- **Signatures written by 6.7.0 and earlier.** The ledger used to sign every entry of an agent whose vault held its unversioned key (`agent-signing-key:{agentId}`), whatever the agent's settings, over the bare `hmac`, and stored plain Base64 with no `v<keyVersion>:`. No release could write that key, since the secrets API allows no `:` in a key name and nothing generated one, so such signatures exist only where the key was written into the vault outside EDDI's API. Such a signature is checked against the legacy key the entry's agent version declares in `identity.publicKey`, whether or not that version has `security.signInterAgentMessages` on: `VALID` when it verifies, `AGENT_KEY_REVOKED` when the agent has revoked that key since, `AGENT_SIGNATURE_INVALID` when it does not verify. When the version declares no legacy key, or the entry names no agent version, nothing can check it, and it is `AGENT_KEY_UNAVAILABLE`.
- **Verdicts.** The agent signature is checked only when the HMAC verified.
  - `AGENT_SIGNATURE_INVALID`: the signature does not verify, is malformed, or is one the ledger would not have written (another key than the version's newest, a key outside its window at the entry's timestamp, or a version with signing off). The signature was altered or forged.
  - `AGENT_KEY_REVOKED`: the agent has revoked the key since (`POST /agentstore/agents/{id}/signing-keys/{keyVersion}/revoke`), or its newest version no longer declares it. A revoked key vouches for nothing, whenever it signed: whoever holds a leaked key and the audit HMAC key also writes the timestamp, so "signed before the revocation" cannot be told apart from a back-dated forgery. Revoking writes a new agent version, so verification asks the agent's newest version as well as the entry's own. The newest version counts even when the agent was soft-deleted since, so revoking a leaked key and then deleting the agent keeps the entries `AGENT_KEY_REVOKED`. Only after a permanent delete is nothing newer left, and those entries are `AGENT_KEY_UNAVAILABLE` anyway. Revoking also deletes the key's private half from the vault, while the deployed version still names it, so once signing can no longer find the key, the entries that version writes carry no signature and report `AGENT_KEY_REVOKED` too, until a version declaring a current key is deployed. That does not happen at once everywhere: the delete is best effort (a vault failure is logged and the key stays), and another node keeps a private key it already loaded for up to 60 seconds. Until then the deployed version goes on signing with the revoked key; those signatures are `AGENT_KEY_REVOKED` like the rest, since the verdict comes from the revocation, not from whether a signature is present. Only when signing finds no key does the ledger log one WARN per agent version and key, and the repeats within ten minutes at DEBUG.
  - `AGENT_SIGNATURE_MISSING`: the entry carries no signature although its agent version would have signed it. The HMAC is computed before the agent signs and cannot cover the signature, so this is how a signature removed from a row shows. It is also what an entry written while the vault could not sign looks like (logged then), which is why it is reported as unproven rather than tampered. So is an entry written while `eddi.audit.agent-signing-enabled` was off, or before agent signing existed, by an agent version whose key was already valid then: a key typed in by hand with an early `validFromMs`, or the legacy `publicKey`, which has no window. A key the engine generates is valid only from its creation, so the entries before it are not expected to carry its signature. It is reported only while `eddi.audit.agent-signing-enabled` is on.
  - `AGENT_KEY_UNAVAILABLE`: the agent version no longer exists (the agent was deleted with `permanent=true`), or a signature written by 6.7.0 or earlier has no declared legacy key to check it against, so the signature cannot be checked. A soft-deleted agent's versions stay in the store unchanged, so its entries keep verifying, and a revocation recorded before the delete still applies. An unsigned entry of a permanently deleted agent is not reported.
  - `AGENT_KEY_LEGACY`: the signature verifies, but its key is a legacy one. Either the agent has **superseded** it since (`POST /agentstore/agents/{id}/signing-keys/{keyVersion}/supersede`), which retires a key that was not compromised, or the key's algorithm is weaker than the **minimum signature algorithm** now in force for the agent (`security.minimumSignatureAlgorithm` of its newest version, or the deployment's `eddi.agents.signing.minimum-algorithm`). Both are read from the agent's newest version, never from the version the entry names, because whoever writes a row chooses that version; the key's strength is read from the key itself. The entry is old evidence, not a finding: it is counted in `agentSignatureLegacy`, and a sweep whose only such entries are legacy ones is still intact. A signature that does not verify is `AGENT_SIGNATURE_INVALID` and a revoked key is `AGENT_KEY_REVOKED`, whatever else is true of the key. A version still deployed when its key is superseded keeps signing with it until the key's private half is deleted, and those entries are `AGENT_KEY_LEGACY` too; see [Agent Signing Keys → Superseding a key](agent-signing.md#superseding-a-key).
  - If the agent store cannot be read, the sweep fails instead of guessing.
- **What it adds.** A `VALID` agent signature proves the agent's key vouched for the row: nobody without that key can produce one. That is the protection, and it holds only where `eddi.audit.hmac-key` is a separate secret: by default the audit HMAC key derives from the vault master key, and whoever holds that key can also decrypt an agent's private key from the vault and sign a forged row. `AGENT_SIGNATURE_MISSING` is narrower. It shows a signature stripped by someone who can edit rows but does not hold the audit HMAC key, since changing anything else would break the HMAC. It does not reveal an unsigned row inserted or rewritten by whoever holds the audit HMAC key, separate or not: whether a signature was expected is decided by the row's `agentVersion` and `timestamp`, which that party writes and HMACs. Naming an agent version that does not sign (every signing agent has one, since an agent is created with signing off) or a time before the key's `validFromMs` makes the row read as one that was never meant to be signed, and it verifies `VALID`.
- **GDPR erasure** decides whether to re-sign a row from its HMAC alone, and the reseal makes a new agent signature when the agent still signs. It does not when the row's agent signature is itself the finding (`AGENT_SIGNATURE_INVALID` or `AGENT_SIGNATURE_MISSING`): the agent would then vouch for a row it never signed, and the only trace of the forgery would be gone. Such a row keeps what it carried, so it reports the same verdict after the erasure. A row whose signature cannot be checked (`AGENT_KEY_UNAVAILABLE`) is not signed afresh either, since nothing showed the agent vouched for it; its old signature covered the old `hmac`, so it is dropped. A signature written by 6.7.0 or earlier that verifies is replaced by one in the current form when the agent version still signs, and dropped when it does not. A row signed with a **superseded** key is not signed afresh either: that key signs nothing new, whether or not its private half is still in the vault. A key that is only below the minimum algorithm does sign the redacted row, as it goes on signing new entries of a deployed version, so the row's verdict follows the minimum in both directions like any other row. Whenever the redaction leaves a row without the signature it had, the marker keeps that signature next to the `originalHmac` it covers (`originalAgentSignature`, with `agentSignatureBeforeRedaction` and `agentSignatureDropped`), and verification checks it: a superseded key's verifies as `AGENT_KEY_LEGACY`, a revoked key's as `AGENT_KEY_REVOKED`, one that cannot be checked as `AGENT_KEY_UNAVAILABLE`, one that does not verify as `AGENT_SIGNATURE_INVALID`. So an erasure does not turn a row of a permanently deleted agent from `AGENT_KEY_UNAVAILABLE` into one that reads as never signed.

### Signing keys and rotation

The signing key is chosen in this order:

1. **`eddi.audit.hmac-key`** (`EDDI_AUDIT_HMAC_KEY`) — a secret for the ledger alone. Rotating the vault master key never touches it.
2. **The key pinned in the vault.** The first time the ledger starts with the vault available, it stores the key derived from the master key *at that moment* in the vault, sealed (insert-if-absent, so every replica pins the same one), and uses that pinned key from then on. A KEK rotation re-wraps the vault's keys, so the pinned value survives it and the ledger's key does not change.
3. **The key derived from the current master key** — what the ledger signs with until the vault is up, and the only option on a deployment without a vault.

Before this, the audit key was always derived from the current master key, so a routine KEK rotation made every entry ever written fail verification after the restart.

Every v5 entry names its key (a truncated HMAC of a fixed label — it identifies the key without revealing it), and is verified with exactly that key. The verification set is the signing key plus every key the deployment can derive: `eddi.audit.hmac-key`, the pinned key, the key from the current master key, and anything listed in `eddi.audit.hmac-previous-keys`. An entry naming a key outside that set cannot be checked. The key id is plain text in the row, though, so anyone able to edit a row can write one, and an unknown id proves nothing by itself. Every key the ledger pins or signs with is therefore **recorded** in the vault as a sealed system value, which cannot be forged without the vault's keys. An entry naming a recorded key the deployment no longer holds reports **`UNKNOWN_KEY`**: not proven intact, counted with the invalid entries, and resolved by listing that key in `eddi.audit.hmac-previous-keys`. An entry naming a key that was never recorded reports **`INVALID`**, like any other row that does not verify. Treat `UNKNOWN_KEY` as unverified, not as clean. Pre-v5 entries name no key, so each key in the set is tried.

A failed pin at startup is retried with backoff (starting at 30 seconds, up to 10 minutes) while entries are signed, so a transient database error does not leave a node on the master-derived key until its next restart. If an operator adopts a new master key after losing the old one (see the Secrets Vault guide, *Lost master key*), the pinned key and the key records are discarded with the rest of the lost key's system values: the ledger pins a new key, and entries signed with the old one report `INVALID` unless the old audit key is listed in `eddi.audit.hmac-previous-keys`.

To rotate `eddi.audit.hmac-key`, set the new value and move the old one into `eddi.audit.hmac-previous-keys`.

### GDPR erasure: redaction, not deletion

`DELETE /admin/gdpr/{userId}` keeps every one of the user's ledger rows — the record that a task ran, when, for which agent version, at what cost, emitting which actions — but removes the user's data from it. Up to 6.5.0 an erasure only replaced the user id, so the verbatim prompt, response, LLM detail and tool calls (a social-security number the user typed, say) stayed in the ledger while the erasure answered `complete: true`.

For each row of the user — found under the raw id and under any pseudonym an earlier erasure gave it, so re-running an erasure after upgrading cleans up rows an older release only pseudonymised:

1. **The queue is flushed first.** Entries still waiting in the write queue are written before anything is redacted. They used to reach the store after the store-side pseudonymisation and were missed by it (the response reported `auditEntriesPseudonymized: 0`). An entry that cannot be stored right now stays queued and is redacted as it leaves the queue; entries produced afterwards by work the erasure cancelled are redacted before they are signed.
2. **The row is verified.** Its HMAC is checked as `/auditstore/verify` would.
3. **The content is replaced.** `userId` becomes the keyed pseudonym; `input` becomes a marker; `output`, `llmDetail` and `toolCalls` are removed. `id`, `conversationId`, `agentId`/`agentVersion`, `taskId`/`taskType`, `stepIndex`/`taskIndex`, `durationMs`, `cost`, `actions`, `timestamp` and `sequence` are kept.

   ```json
   "input": {
     "gdprRedaction": {
       "reason": "GDPR Art. 17 erasure",
       "redactedAt": "2026-10-03T09:12:44.512Z",
       "redactedFields": ["input", "output", "llmDetail", "toolCalls"],
       "originalHmac": "v5:3f0c…:9a1e…",
       "integrityBeforeRedaction": "VALID"
     }
   }
   ```

   When the redaction leaves the row without the agent signature it had (see [Agent signatures](#agent-signatures)), the marker has three more fields: `"agentSignatureBeforeRedaction"`, `"agentSignatureDropped"` with the reason in words, and `"originalAgentSignature"`, the signature itself, which covers `originalHmac`. It holds no personal data; an ML-DSA one adds a few kilobytes to the row. Verification goes by the signature, not by the other two fields: whoever holds the audit HMAC key can write any marker, but cannot make the agent's signature. A marker without one reads `AGENT_SIGNATURE_MISSING` for a row the agent would have signed, and so does one carrying a signature of a key that is current, because a genuine erasure signs such a row afresh. There is one exception to that: where the erasure could not sign (the private key was not in the vault, or `eddi.audit.agent-signing-enabled` was `false`), a row whose key was below the minimum keeps only the signature in its marker and reads `AGENT_KEY_LEGACY`. If the minimum is lowered afterwards, that key counts as current again: the row then reads `AGENT_SIGNATURE_MISSING` while the deployment signs, and `VALID` while `eddi.audit.agent-signing-enabled` is `false`, which reports no unsigned row.

   What the retained signature proves is that the agent signed an entry whose HMAC was `originalHmac`, not what that entry said: the content is gone. Whoever holds the HMAC key can therefore move the pair from another row signed with the same superseded key onto a forged "redacted" row. A [checkpoint](#checkpoints) that covered the row exposes this, since `originalHmac` must lead back to the row's own leaf.

4. **Only a row that verified is re-signed.** It gets a new v5 HMAC over its redacted form, so it verifies as `VALID` afterwards; the marker — with the original HMAC, which lets an auditor holding an earlier copy of the row match the two — is inside that signature and cannot be edited or stripped. A row that did **not** verify (tampered, signed with a key this deployment no longer holds, or unsigned) is redacted but keeps its old HMAC, so it keeps failing verification: redaction never turns a failing row into a passing one. Its marker records the verdict at the time.

The **chain survives**: no row is deleted and no `sequence` changes, so `/auditstore/verify` still reports `INTACT` for the conversation. The GDPR compliance events and the administrative-action records carry no conversation content; they are pseudonymised, not redacted.

The write is conditional on the row's stored HMAC, and the erasure is reported as **incomplete** (`complete: false`, failed step `auditRedaction`) when any row could not be redacted. `auditEntriesRedacted` in the response counts the rows redacted, including queued entries redacted on their way out of the queue.

**Not reached by an erasure:** the write queue of any *other* replica — only the node serving the request flushes its own queue and rewrites its own late entries, so an entry of the user still queued on another node (up to one flush interval, 3 s by default) lands raw after the sweep; re-run the erasure to redact it (the response then counts it under `auditEntriesRedacted`); the [dead-letter sink](#failure-handling); and copies outside EDDI (database backups, log shippers). The [GDPR guide](gdpr-compliance.md#the-audit-dead-letter-sink-holds-personal-data-and-erasure-does-not-reach-it) covers both.

**`eddi.audit.erasure-mode=pseudonymize`** keeps the behaviour of earlier releases — the user id only — for a deployment under a legal hold that requires the content itself. It logs a WARN at startup, and the erasure response then reports `auditEntriesRedacted: 0`.

### Administrative actions

Every **mutating** REST request — `POST`, `PUT`, `PATCH`, `DELETE` — outside the conversational data plane that reaches an endpoint writes one ledger record, whatever the endpoint answered — so a call the endpoint refused (a `403` from its `@RolesAllowed` check, a `404`, a `409`) is on record as well. A request turned away **before** it reaches an endpoint is not: a `401`/`403` from an HTTP path policy (the authentication layer runs before resource matching) and a path no endpoint serves. Your reverse proxy's access log or Keycloak's event log covers those:

| Field | Value |
| ----- | ----- |
| `userId` | the caller's principal, or `anonymous` when authentication is off |
| `taskId` / `taskType` | `ai.labs.admin` / `admin` |
| `input` | `method`, `path`, `resource` (the endpoint class and method); when the response's `Location` names a configuration version (an `eddi://ai.labs.…` URI, as a successful create or update answers), also `resultUri`, that version; a delete, a refused write and any other response without such a `Location` carry none; for every write a change note is read for — a configuration write, agent setup, group template instantiation, an import or sync, a sharing change — also `changesetId` (the id its rows in the [configuration change history](config-change-history.md) carry) and, when the write had a change note and the ledger signs, `noteDigest` (see below). An MCP tool call's record carries the call's `changesetId` the same way, and `noteDigest` once MCP tools take a note (a later release) |
| `output` | `status` — the HTTP status of the response |
| `actions` | `ADMIN_<method>` |

That covers configuration changes (every `…store` resource), deployments (`/administration`), the vault (`/secretstore`), backup import/export and sync (`/backup`), GDPR and other administrative endpoints (`/admin`), conversation deletion (`/conversationstore`), schedules, groups and channel integrations. **Not recorded** here: reads; the conversation and chat APIs (`/agents`, `/userconversationstore`, `/chat` — audited per pipeline task instead); `/v1`, `/a2a`, OAuth and channel callbacks (`/connections`, `/integrations`); the MCP transport and the UI shells. What is excluded is listed, so a new administrative endpoint is covered by default. An **admin-only** endpoint under those roots is recorded all the same — one whose `@RolesAllowed` does not admit `eddi-user`, such as the conversation state reset (`PATCH /agents/{conversationId}/state`) and the managed-conversation mappings (`POST`/`DELETE /userconversationstore/userconversations/{intent}/{userId}`): its roles make it administrative wherever its path lives.

A record never holds the request body, the text of a change note or the request's query string; `resultUri`, where there is one, names the configuration version the write produced, `?version=` included. A path parameter that names a person (`userId` and the like) is replaced by that person's keyed pseudonym, so erasing a user does not leave their id in a `DELETE /admin/gdpr/…` record. The records have no conversation, so they take no chain position; they are HMAC-signed like every other entry.

**The reason for a configuration change is signed without being stored.** `noteDigest` is `v1:<key id>:<hex>`: HMAC-SHA256 of the length-prefixed `changesetId` and the note, under a key derived from the audit signing key with its own label. The record's HMAC covers it, so a note edited in the change history no longer matches a signed record, and a substituted digest breaks the record's signature. The note itself stays in the change history, where it can be erased; the digest cannot be reversed without the key, and binding it to the changeset means the same note in two records gives two different digests. A ledger without a signing key records no digest, since an unkeyed hash of a short note could be guessed. `AuditLedgerService.noteDigestMatches` checks a note against a digest under the signing key or any retired key still accepted for verification; the change history's read API, which will show whether a note matches, is phase 2 of the [change-tracking plan](../planning/config-change-tracking-plan.md).

**MCP:** tools that act through the REST API over the loopback — agent, resource, trigger and channel-integration create/update/delete — reach this filter with the MCP caller's identity. A caller their own role gate refuses never reaches it, so that refusal is recorded by the MCP interceptor instead (`@McpAudited(refusalsOnly = true)`): method `MCP`, path `/mcp/<tool>[/<target id>]`, status `403`. A call that gets past the gate is the filter's entry alone. `delete_user_data` and `export_user_data` call the GDPR service directly, so they write the record themselves: method `MCP`, path `/mcp/<tool>/<pseudonym of the subject>`, `resource` `McpGdprTools#deleteUserData` or `#exportUserData`, the MCP caller as `userId`, and as `status` the code the REST surface answers for the same outcome — `200`, `207` (an erasure that lost a step, or an export bundle that is not everything), `400` (no `userId`, no `CONFIRM`), `403` (the caller lacks `eddi-admin`) or `500`. The GDPR service's own compliance event (`GDPR_ERASURE`, `GDPR_EXPORT`) still names the subject's pseudonym only; this record is the one that says who asked. The other in-process MCP tools that change state (deploy/undeploy, schedules, groups, team tasks, user memories, setup, team budgets, spend-control changes and the like) are recorded the same way by an interceptor (`@McpAudited`): path `/mcp/<tool>/<target id>…[/<pseudonym of the subject>]` — the target ids are the agent, group, schedule or other resource ids the call named, with `%` and `/` escaped and at most 128 characters each — and as `status` the outcome read from the tool's error code (`200`; `400`, `403`, `404`, `409`, `429` for a refusal; `500`). Every outcome is recorded, a refusal included. See [MCP server](mcp-server.md#errors-audit-and-result-bounds) for the list.

A deployment that puts an agent's [legacy Slack connectors](slack-integration.md#rules-for-legacy-connectors) into service (`approveChannels=true`) adds one record per connector, since its own record leaves the query string out: `method` `CHANNEL-APPROVED`, `path` `/administration/production/deploy/<agentId>/<version>/<channelId>`.

List them with [`GET /auditstore/admin-actions`](#list-administrative-actions). Switch the records off with `eddi.audit.admin-actions.enabled=false`.

### Team library records

Every operation on a [team document library](workspaces.md#team-document-libraries) writes one record, whichever surface it came through — the library tools, REST or [MCP](mcp-server.md#document-library-tools-5). Like administrative actions, the records have no conversation and take no chain position, are HMAC-signed, and never fail the operation they describe. `GET /auditstore/document-library` lists them; given a document's reference as `document`, it computes the `documentId` itself.

**They are best effort.** A record is handed to the ledger after the operation has committed. If the ledger does not take it (its queue is full, or the hand-off fails), the operation stands and no record of it exists; nothing re-creates it later. Every such case is logged at WARN and counted in `eddi_document_library_audit_lost_total`: alert on that counter if the trail has to be complete. A disabled ledger records nothing and counts nothing.

**A standing team's scheduled run has no acting user.** What it opens or searches is recorded with `userId` `system:team-cadence` and `output.discussionId`, the group discussion that did it. The person who set the cadence up is not named: they did not open the document.

| Field | Value |
| ----- | ----- |
| `userId` | the acting user — pseudonymised by a GDPR erasure like every other record |
| `taskId` / `taskType` | `ai.labs.documents.library` / `documentlibrary` |
| `input` | `action`: `TEAM_LIBRARY_ADDED`, `_OPENED`, `_SEARCHED`, `_SHARED_ONWARD`, `_DOWNLOADED`, `_REMOVED`, `_RESTORED`, `_MOVED`, `_EXPIRED`, `_SETTINGS_CHANGED`, `_DELETED`, `_CONTRIBUTOR_PSEUDONYMIZED`, `_ORPHANED` or `_RETURNED` |
| `output` | `surface` (`tool`, `rest`, `mcp`, `system`), `team` (`team:<path>`), `documentId` (the first 16 bytes of the SHA-256 of the document's reference, hex — never the reference itself); an add also `actingAs` (when a mandatory approval confirmed it: `USER` — the tool refuses an administrator's approval on the user's behalf, so `ADMIN_ON_BEHALF` and `onBehalfOf`, the user's keyed pseudonym, are defined but not written in this release); a search `matched`, the number of documents found; a move `toTeam`; a share onward `target` (for a handoff, `handoff <id> to group <groupId>`); a deletion by the system `reason` (`contributor_erased`, `orphaned`) |
| `actions` | the `action` |

A record never holds a search query, a title, a file name or any text of the document. An administrator who holds a document's reference finds its records with `GET /auditstore/document-library?document=<reference>`; the server computes the `documentId`. In this release the tools, REST and MCP write `ADDED`, `OPENED`, `SEARCHED`, `DOWNLOADED`, `REMOVED`, `RESTORED`, `MOVED` and `SETTINGS_CHANGED`, and a filed [handoff that carries files](team-handoff.md#files-with-a-handoff) writes one `SHARED_ONWARD` per document (`output.target` names the handoff and the receiving group). The system writes, with `userId` `system:document-library`: `EXPIRED` for a document past the team's retention, `DELETED` for one whose contributor was erased under `delete` or whose team no longer exists, `CONTRIBUTOR_PSEUDONYMIZED` for one kept by an erasure, and `ORPHANED` and `RETURNED` for a library whose team is gone or back. They name no person.

### Keyed GDPR pseudonyms

GDPR erasure replaces a user id in the ledger with a pseudonym. Up to v4 both the signature's identity token and the stored pseudonym were `gdpr-erased:<sha256(userId)>` — an unsalted hash, so anyone with a list of candidate ids could tell whose rows were erased. v5 rows use `gdpr-erased:k1:<HMAC(key, userId)>`, computed under a key derived from the signing key, which cannot be recomputed without it; erasure writes that form into the v5 rows each key signed. Rows written before v5 still receive the unkeyed form, because their signatures cover it — changing it would make them read as tampered. The database logs use a keyed form too (`gdpr-erased:k1:…`, or `gdpr-erased:s1:…` under a per-deployment salt); only legacy log rows and an erasure that cannot read the salt carry the unkeyed form.

To verify entries have not been tampered with, use the verification endpoints above rather than recomputing digests by hand — verification has to pick the canonicalizer from the entry's own version tag.

### Canonical form versioning

The stored value carries the version of the canonical form it was computed over, and verification picks the canonicalizer from that tag:

| Stored value      | Canonical form | Written by                                  |
| ----------------- | -------------- | ------------------------------------------- |
| `v5:<key id>:<hex>` | v5           | current                                     |
| `v4:<hex>`        | v4             | before the signing key was named and the pseudonym keyed |
| `v3:<hex>`        | v3             | before the timestamp was signed as epoch-millis |
| `v2:<hex>`        | v2             | before the identity token and `sequence`    |
| `<hex>` (no tag)  | v1             | before delimiter escaping                   |

**v1** joined keys and values with `=`, `,`, `{}`, `[]` and `|` without escaping them, so the map-to-string mapping was not injective: `{"a": "x", "b": "y"}` and `{"a": "x,b=y"}` canonicalize to the same bytes and therefore share one valid HMAC — a tampered entry could verify as intact. That became reachable once `toolCalls` started carrying tool-trace `arguments`/`result` strings, which the model and the user write.

**v2** escapes every delimiter inside keys and scalars and type-tags every value (`s:` scalar, `m` map, `l` list, `n` null), so a string can never render like a nested structure.

**v3** changes two fields: the user identifier is signed through an identity token rather than verbatim, so a GDPR pseudonymisation no longer invalidates the signature it had, and the per-conversation `sequence` joins the signed payload, so an entry cannot be renumbered and a deletion leaves a gap verification can see.

**v4** signs the timestamp as epoch milliseconds instead of `Instant.toString()`. No backend stores the precision v3 signed — PostgreSQL's `TIMESTAMPTZ` keeps microseconds, MongoDB's `Date` keeps milliseconds — so an entry read back never carried the value that had been signed and no v3 digest recomputed cleanly. Milliseconds is the coarser floor of the two, so a v4 signature round-trips through either backend without loss.

Verification never falls back from v2 to v1 — that would hand the collision straight back — and pre-existing untagged rows keep verifying under v1, so an upgrade does not turn the historical ledger into a wall of "tampered".

### Chain sequences and multi-replica deployments

The `sequence` signed into v3/v4 is a per-conversation chain position, allocated from a
counter each node seeds by reading `MAX(sequence)` for that conversation from the store.
That one read also tells a conversation with no stored rows (it starts at 0) from one whose
rows predate the sequence (it continues from the row count, a second read).

**That read is not an atomic reservation.** Entries sit in a node-local queue for up to
`eddi.audit.flush-interval-seconds` before the store can see them, so two nodes serving
consecutive turns of the *same conversation* inside that window both read the same maximum
and both hand out the positions after it. Neither backend indexes
`(conversationId, sequence)` uniquely, so the duplicate is stored, and
`/auditstore/verify` grades a duplicate exactly like a deletion — `BROKEN`.

**Cluster mode removes the problem.** With `eddi.messaging.type=nats` (see
[Clustering](clustering.md)) each position comes from one compare-and-set counter per
conversation in the NATS JetStream KV bucket `<prefix>_AUDIT_SEQ`, seeded from the store's
`MAX(sequence)` the first time a conversation is seen, so no two replicas hand out the same
position. `eddi_cluster_audit_sequence_total{outcome}` counts the allocations (`allocated`),
the entries whose compare-and-set kept losing (`conflict`) and the entries written while NATS was
unreachable (`unsequenced`). Both of the latter are stored **without** a chain position rather
than with one another node might already have handed out.

> **Known limitation — operational requirement:** a multi-replica deployment **without cluster
> mode** needs **conversation affinity** (route every turn of one conversation to the same node)
> for chain integrity — and EDDI does not support several in-memory replicas in the first place.
> Without it, duplicate sequences are produced and `/auditstore/verify` grades the affected
> conversations `BROKEN`. HMAC verification of individual entries still holds — only the
> chain-continuity check is affected.

**Why the store does not allocate.** Allocating in the database would need storage-level
atomic allocation — PostgreSQL `UPDATE … RETURNING` on a per-conversation counter row,
MongoDB `findOneAndUpdate` with `$inc` — plus a unique `(conversationId, sequence)`
constraint and a retry on collision. It is tracked as follow-up work rather than shipped here
because it moves a store round trip from once per conversation to once per *entry*, on the
pipeline thread, and it is a schema change on both backends.

The unique constraint on its own would make things worse, not better: without the allocator
that makes collisions impossible, a rejected insert **silently drops an audit record**,
whereas the duplicate it prevents at least surfaces as a detectable `BROKEN` verdict.

**Detection in the meantime — `eddi_audit_sequence_collisions_total`.** After each flush the
ledger re-reads `MAX(sequence)` for the conversations it just wrote. If the store already
holds a position this node has not handed out yet, another replica is allocating for the same
conversation: the ledger logs a WARN naming the conversation, increments
`eddi_audit_sequence_collisions_total`, and continues its own chain past the foreign rows. An
operator running without affinity therefore sees the problem in metrics instead of
discovering it at verify time.

- Any non-zero value means two nodes allocated for one conversation — several replicas without
  cluster mode. In cluster mode it stays at zero.
- It is a **partial** detector: two nodes that hand out exactly the same range leave a stored
  maximum consistent with both counters, and only `/auditstore/verify` sees that duplicate.
- Cost is one indexed `MAX(sequence)` read per conversation per flush, on the ledger's writer
  thread — never on the pipeline thread.

## Checkpoints

> **Status:** Available since v6.8.0. Off by default.

A checkpoint is a signed statement about a set of ledger entries: "these entries, with these HMACs and these agent signatures, were in the ledger when this was signed". It is signed with a post-quantum key (ML-DSA-87, FIPS 204), and it is computed from values anyone holding an exported row can recompute, without the ledger's HMAC key.

It does two things the HMAC and the agent signatures cannot do on their own:

- **A third party can check it.** The HMAC is symmetric, so only a holder of the key can verify it. A checkpoint is verified with a public key.
- **It keeps agent signatures meaningful if Ed25519 is broken.** An agent's signature on an entry may be Ed25519, as every key made before 6.8 is. Someone who can forge Ed25519 and write to the database can add an entry with a forged signature and an old timestamp. A checkpoint signed *before* such an attack existed proves which entries and which agent signatures were already there. Entries that no checkpoint covers have no such proof, and a checkpoint cannot be made for the past: every period without one is evidence that can no longer be created.

### What a checkpoint covers, and what it does not

A checkpoint commits to each covered entry's `id`, `conversationId`, `sequence`, `hmac` and agent signature. It does not contain the entry's content. The content is bound through the HMAC, which covers every field of the entry, so:

- **Without the HMAC key** an auditor can show that an entry with this id, chain position, HMAC and agent signature existed when the checkpoint was signed, and (for a signing agent) verify the agent's signature over that HMAC with the agent's public key.
- **With the HMAC key** (`/auditstore/verify`, or the checkpoint verification below, which runs the same check) the entry's content is shown to be the content that HMAC was computed over.

A checkpoint proves nothing about entries written without an HMAC (no signing key configured) beyond their id and position.

**Limits to know about:**

- A checkpoint is stored in the deployment's own database. Someone who can write to that database, and holds neither the vault's keys nor the ledger's HMAC key, cannot forge a checkpoint, cannot make an uncovered entry look covered, and cannot change a covered entry unnoticed. What they can still do is:
  - **delete the newest checkpoints.** Nothing after them names them, so verification cannot see it. The entries they covered are covered again by the next run, but only from that later time on;
  - **stop new checkpoints, loudly.** A row written by hand as the newest checkpoint is not chained onto. Every run then fails with a message naming the row, is counted in `eddi_audit_checkpoint_runs_total{outcome="failed"}` and is written to the schedule's fire log as failed, until the row is removed. Alert on that counter;
  - **break what verification reports**: remove or alter rows so that checkpoints read `CHAIN_BROKEN`, `ROOT_MISMATCH` or `ENTRIES_CHANGED`. That is detection working, not evidence forged.

  [Publish the checkpoints](#publishing-checkpoints) outside the deployment, or at least export them regularly and store them where a database administrator cannot reach: a copy held elsewhere is what makes the deletion of the newest checkpoints visible.
- The time in a checkpoint (`created`) is the signing node's clock. It is signed, so it cannot be changed afterwards, but nothing outside the deployment attests it. A copy you exported on a known date is what proves a checkpoint existed by then.
- The private key is in the secrets vault. Someone who holds the vault master key can sign anything.

### Enabling

| Property | Default | Description |
| --- | --- | --- |
| `eddi.audit.checkpoints.enabled` | `false` | Write checkpoints on a schedule. Needs the secrets vault (`EDDI_VAULT_MASTER_KEY`), which holds the signing key |
| `eddi.audit.checkpoints.interval` | `PT1H` | Period of the scheduled run (ISO-8601 duration, at least one minute) |
| `eddi.audit.checkpoints.settle-delay` | `PT5M` | How far behind the clock a checkpoint's window ends. Entries reach the database a few seconds after the event they record (longer while the store is failing), so a window that ended "now" would close before its last entries arrived |
| `eddi.audit.checkpoints.lookback` | `PT6H` | How far before the previous window's end each run looks for entries that arrived after their window had closed. Such an entry is covered by the next checkpoint; one that arrives later than this is reported as uncovered |
| `eddi.audit.checkpoints.max-entries` | `10000` | Target number of entries per checkpoint (1 to 100000). A backlog, such as the whole existing ledger on the first run, is cut into several checkpoints, at most 50 per run |
| `eddi.audit.checkpoints.key-version` | `1` | Version of the checkpoint key new checkpoints are signed with. See [Checkpoint key](#checkpoint-key) |

With the flag on, EDDI creates a system schedule named `audit-checkpoints` at startup. It cannot be created, changed or deleted over the schedule API. Changing the interval takes effect at the next restart. With the flag off, nothing is written: an `audit-checkpoints` schedule left from before keeps firing and does nothing.

The first run covers the existing ledger from its first entry, so agent signatures made before checkpoints were switched on are covered too.

A failed run never affects the ledger: entries are written, signed and verified exactly as without checkpoints. The run is counted (`eddi_audit_checkpoint_runs_total{outcome="failed"}`), logged, recorded as a failed fire of the schedule, and the next run covers what it missed.

### Checkpoint key

One ML-DSA-87 key pair per deployment and key version. It is generated the first time it is needed and stored in the secrets vault as a sealed system value, next to the ledger's pinned HMAC key: it is not listed, resolvable or deletable through the secrets API, it survives a rotation of the vault master key, and every replica uses the same one.

```
GET /auditstore/checkpoints/keys
```

returns the public half of every key version: `version`, `algorithm`, `keyId` (SHA-256 of the key's X.509 SubjectPublicKeyInfo, as hex), `publicKey` (Base64 DER) and `publicKeyPem`. With checkpoints enabled, the call creates the current version if it does not exist yet.

**Pin the public key outside the deployment** as soon as checkpoints are enabled: read it once, and record the `keyId` and the key where your auditors will find it (a signed document, your compliance system, a second organisation). Every checkpoint names the `key-id` it was signed with inside the signed statement. An auditor compares that with the pinned value and does not have to trust the deployment's answer at verification time.

**Rotation.** Set `eddi.audit.checkpoints.key-version` to the next number on every node and restart. New checkpoints are signed with a new key pair; pin its public half as above. Earlier versions stay in the vault and their checkpoints keep verifying. There is no revocation and no way to delete a version: if a private key is suspected to be compromised, rotate, and treat checkpoints signed by the old version after the suspected time as unproven. Lowering the number again signs with the older key. The number can be at most 1000.

**A key version that has signed a checkpoint is never created a second time.** If the vault no longer holds it, for example after a restore from a backup taken before the key was made, the run fails with a message that names the checkpoint and the key id, and writes nothing. A new pair under the same version number would sign checkpoints your pinned public key does not verify. Restore the vault's system values before the next run. Moving to an unused `key-version` does not resume checkpoints: the writer first verifies the newest checkpoint, with the key of that checkpoint's own version, so it needs the old key back.

### Format (version 1)

The format is permanent: a checkpoint written today must be verifiable in ten years by someone who has only this page. A change to any byte of it is a new version with a new prefix (`eddi-audit-checkpoint-v2`), verified alongside this one. All hashes are SHA-256. `||` is concatenation. Integers are big-endian.

**Leaf.** One per covered entry:

```
leaf hash = SHA-256( 0x00
                  || "eddi-audit-checkpoint-v1:leaf\n"
                  || text(id)
                  || text(conversationId)
                  || int64(sequence)
                  || text(hmac)
                  || digest(agentSignature) )

text(x)   = 0x00                                    if x is absent (null)
          = 0x01 || uint32(byte length) || UTF-8(x)  otherwise (an empty string is present)

digest(s) = 0x00                                    if the entry has no agent signature
          = 0x01 || SHA-256( "eddi-audit-checkpoint-v1:agent-signature\n" || UTF-8(s) )   otherwise (32 raw bytes)
```

- `id`, `conversationId`, `hmac` and `agentSignature` are the strings exactly as the REST API returns them (`agentSignature` including its `v<keyVersion>:` prefix; `hmac` including its `v5:<keyId>:` prefix). On PostgreSQL the id is the lower-case UUID.
- `sequence` is the entry's chain position as a signed 64-bit integer; `-1` for an entry outside a chain.
- The two domain strings end with a line feed (`0x0A`).
- The user id, the timestamp and the content are deliberately not part of the leaf. An erasure replaces the user id and the content, and the HMAC already covers all three.

**Order.** Leaves are ordered by the entry's timestamp in whole milliseconds, then by the UTF-8 bytes of its id. The order is also stored with the checkpoint (`/leaves`), so a verifier never has to derive it.

**Tree.** RFC 6962, section 2.1, over the leaf hashes in order:

```
root({})            = SHA-256("")                                  (never signed: EDDI writes no empty checkpoint)
root({l0})          = l0
root({l0 … ln-1})   = SHA-256( 0x01 || root({l0 … lk-1}) || root({lk … ln-1}) )
                      where k is the largest power of two smaller than n
```

The `0x00` in front of the leaf data and the `0x01` in front of an inner node keep one from being passed off as the other.

**Statement.** What is signed: eleven ASCII lines, each ended by one line feed, in this order, with no other bytes.

```
eddi-audit-checkpoint-v1
number=<decimal, 0-based position in the chain>
previous=<64 hex: SHA-256 of the previous checkpoint's statement; 64 zeros for number 0>
from=<decimal epoch milliseconds, inclusive>
to=<decimal epoch milliseconds, exclusive>
leaves=<decimal number of leaves>
root=<64 hex: the Merkle root>
created=<decimal epoch milliseconds: when it was signed>
key-version=<decimal>
key-id=<64 hex: SHA-256 of the signing key's SubjectPublicKeyInfo>
algorithm=ML-DSA-87
```

Hex is lower-case. `from` equals the previous checkpoint's `to` (0 for the first), so the windows join without a gap.

**Signature.** ML-DSA-87 as specified in FIPS 204 (pure ML-DSA: no pre-hash, empty context string) over the statement bytes, Base64. The signature is randomised, so signing the same statement twice gives different bytes; that is why `previous` is the hash of the statement and not of the signature.

**What the window means.** Every entry with a timestamp in `[from, to)` that the scan of the ledger observed when the checkpoint was made is a leaf of this checkpoint or of an earlier one. The scan and the signature do not share a database snapshot: an entry that a delayed flush writes after its range was scanned, but before signing, is not in the checkpoint although it existed at `createdAt`. `settle-delay` keeps the window's end behind the flush, and a later run's look-back, or `POST /auditstore/checkpoints?lookback=…`, covers what slipped through. A checkpoint may also contain leaves with a timestamp *before* its `from`: entries that reached the database after their window had been closed. An entry with a timestamp inside a closed window that is a leaf of no checkpoint was not in the ledger when that window was scanned; it may still have existed when the checkpoint was signed (the delayed flush above), so an uncovered entry alone does not date its arrival.

### GDPR erasure after a checkpoint

An [erasure](#gdpr-erasure-redaction-not-deletion) rewrites the erased user's rows: the content is removed, the row gets a new HMAC over its redacted form, and the agent signature is made afresh or dropped. The leaf of such a row can therefore no longer be recomputed from the row alone. Two things make it recomputable anyway, without keeping any of the erased data:

- the redaction marker keeps the row's `originalHmac`, inside the new HMAC;
- the checkpoint stores, next to each leaf, the digest of the agent signature the entry carried (`signatureDigest`, the `digest(agentSignature)` value above).

Verification recomputes the leaf from the row's `id`, `conversationId`, `sequence`, the marker's `originalHmac` and the stored `signatureDigest`. If that gives the leaf hash, the entry is reported as **redacted after the checkpoint**, and the checkpoint stays valid: it still proves the original entry and its agent signature existed. A row that was changed in any other way, including a row carrying a redaction marker that does not lead back to its leaf, is reported as **changed**, as far as the leaf can see: the fields it does not contain are bound only by the ledger's HMAC (see below).

A marker is text in the row, and someone who can write to the database can write one. That is why checkpoint verification also runs the ledger's own check (`ledgerIntegrity` below) on every covered row: a genuinely redacted row verifies under the ledger's HMAC key. A row dressed up as redacted by someone who does **not** hold that key does not, and the checkpoint is then reported as `LEDGER_CHECK_FAILED` with the row's id.

Someone who **does** hold the ledger's HMAC key can re-sign a row, so that check does not stop them. Two things still hold. A row is accepted as redacted only in the exact shape an erasure leaves: `input` holds the marker and nothing else, and `output`, `llmDetail` and `toolCalls` are gone. A marker next to content of any kind is reported as **changed**. And what remains possible for a holder of that key, removing an entry's content the way an erasure does, is reported as a redaction, which it then is in effect: the content is gone, the checkpoint still proves the original entry existed, and no other content can be put in its place. The leaf omits the entry's timestamp and action fields on purpose (backend precision, pseudonymisation), so a holder of the key can also change those fields of a row that carries an erasure marker without the checkpoint noticing.

Leaf hashes and signature digests are hashes of keyed or high-entropy values (an HMAC, a signature). They contain nothing of the erased content and cannot be reversed to it.

### Checkpoint REST API

All endpoints require the `eddi-admin` role.

```
GET  /auditstore/checkpoints?skip=0&limit=50          # newest first
GET  /auditstore/checkpoints/status                   # enabled, interval, count, newest checkpoint, public keys, publication sinks
GET  /auditstore/checkpoints/keys                     # public keys, to pin
GET  /auditstore/checkpoints/{number}                 # one checkpoint, its statement text and its hash
GET  /auditstore/checkpoints/{number}/leaves?skip=0&limit=1000   # entry id, leaf hash and signature digest, in tree order
GET  /auditstore/checkpoints/verify?from=0&limit=10   # verify checkpoints against the ledger
POST /auditstore/checkpoints?lookback=P7D             # write a checkpoint now
```

`POST` runs the same job as the schedule and answers with its `outcome` (`CREATED`, `IDLE` when nothing was waiting, `LOST_RACE` when another node wrote the checkpoint first, `BUSY` when this node is already writing one), the number of checkpoints written and the entries they cover. It is refused with `409` while checkpoints are switched off. The optional `lookback` (ISO-8601 duration, at most `P366D`) replaces the configured look-back for this run: use it to cover entries that arrived too late for the scheduled runs.

**Verification** checks, for each checkpoint and in this order:

| `status` | Meaning |
| --- | --- |
| `VALID` | Everything below checks out |
| `KEY_UNAVAILABLE` | The vault is unavailable or holds no key of the checkpoint's key version, so the signature could not be checked here |
| `SIGNATURE_INVALID` | The signature does not verify under the vault's key of that version, the `key-id` differs from that key, or a signed field is malformed: the checkpoint was altered or is not this deployment's |
| `CHAIN_BROKEN` | The checkpoint does not continue the one before it: the predecessor is missing, `previous` is not the hash of its statement, or the windows do not join. A checkpoint was removed, replaced or inserted |
| `ROOT_MISMATCH` | The stored leaves do not hash to the signed root, their number differs from the signed count, or a leaf row is stored at a position the checkpoint does not sign: the leaf list was altered |
| `ENTRIES_CHANGED` | The checkpoint is intact, but the ledger no longer matches it: a covered entry is gone (`missingEntries`) or its id, conversation, chain position, HMAC or agent signature changed other than by a recorded erasure (`changedEntries`) |
| `LEDGER_CHECK_FAILED` | The checkpoint is intact and every covered row still matches its leaf, but a covered row fails the ledger's own check (`ledgerFailedEntries`, with ids): its `/auditstore/verify` verdict is `INVALID`, `UNKNOWN_KEY` or `AGENT_SIGNATURE_INVALID`. The leaf binds the HMAC and only the ledger's key binds the HMAC to the content, so this is how rewritten content shows: under an untouched HMAC, or behind a redaction marker written by hand. Not raised for an unsigned row or for an agent signature that merely cannot vouch (missing, revoked or unavailable key); those are counted in `ledgerIntegrity` only. Never raised when the ledger has no signing key |

Each result also reports `intactEntries`, `redactedEntries` (see above), up to 20 ids each of the missing, changed and uncovered entries, and:

- `uncoveredEntries`: entries the ledger holds with a timestamp inside this checkpoint's window that are a leaf of no checkpoint. They do not make the checkpoint invalid, which never claimed them. They are either late arrivals that missed the look-back (cover them with `POST …?lookback=`; they are then proven from that later checkpoint's time on) or entries inserted afterwards with an old timestamp. Entries newer than the look-back can show up here until the next run. An entry counts as covered only when a checkpoint with a valid signature lists it, that checkpoint's stored leaves match its signed root, and the leaf recomputes from the entry (see *What covers an entry* below); this includes checkpoints outside the range being verified, so read this number together with a sweep of the whole chain.
- `ledgerFailedEntries` and up to 20 `ledgerFailedEntryIds`: see `LEDGER_CHECK_FAILED` above.
- `ledgerIntegrity`: for the covered entries, how many have each [per-entry verdict](#verify-a-conversations-integrity) of `/auditstore/verify`, checked with the deployment's HMAC key and the agents' public keys. Empty when the ledger has no signing key.

**What covers an entry.** Only a leaf a checkpoint signs, checked three ways before it counts (once per checkpoint per run or verification call): the checkpoint's signature verifies; its stored leaves at the positions 0 to its leaf count less one are exactly the ones its signed root commits to; and the leaf recomputes from the entry as it is stored now, or through the entry's erasure marker ([above](#gdpr-erasure-after-a-checkpoint)). The root binds a leaf's hash, not the entry id stored next to it, so a leaf row pointed at another entry covers neither. This holds for the writer deciding what still needs covering as well as for `uncoveredEntries`. The rows are in a database someone may be able to write to. A leaf row added at any other position covers nothing and turns its checkpoint into `ROOT_MISMATCH`; a checkpoint row numbered below 0 (or, on MongoDB, with an `_id` or a leaf `index` that is not an integer) covers nothing, is left out of every read of the chain and is counted in the report's `strayCheckpointRows` (a leaf row: as a stray leaf of its checkpoint). An entry altered after its checkpoint no longer recomputes to its leaf, so it is uncovered from then on: the earlier checkpoint reports it as changed, and a run whose look-back reaches it signs it again as it is now. For a checkpoint whose signature does not verify, `uncoveredEntries` is not computed: a row that is no checkpoint has no window.

The report's `allValid` is true when every checkpoint in it is `VALID` and `strayCheckpointRows` is 0.

**One call does a bounded amount of work.** `limit` defaults to 10 checkpoints and is capped at 100. Verifying reads every covered entry in full and checks it under the ledger's keys, so a call also stops once it has checked 50,000 leaves (it always finishes the first checkpoint, whatever its size). That budget counts leaves only: the scan of each verified window for uncovered entries reads every ledger entry in the window and is not charged to it, so a call over a few checkpoints with large windows can read far more of the ledger than the budget suggests; plan verification load by window size, and lower `limit` on a busy ledger. When it stopped for that reason `truncated` is true. `nextFrom` is the number of the first checkpoint the call did not verify, or null when the chain was verified to its end: sweep a long chain by passing it as `from` until it is null.

What verification cannot see is the removal of the **newest** checkpoints: nothing after them names them. Compare `totalCheckpoints` and the newest checkpoint's hash with your exported copy.

### Publishing checkpoints

A database writer cannot forge a checkpoint, but can delete the newest ones: nothing after them names them. Sending each checkpoint somewhere the database's writers cannot reach closes that gap. Two sinks, both off by default:

| Property | Default | Description |
| --- | --- | --- |
| `eddi.audit.checkpoints.publish.log.enabled` | `false` | Write one INFO line per checkpoint to the logger `eddi.audit.checkpoint.publication` |
| `eddi.audit.checkpoints.publish.webhook.enabled` | `false` | POST each checkpoint to `webhook.url` |
| `eddi.audit.checkpoints.publish.webhook.url` | *(empty)* | The receiver, an `https` URL. Called like an alert webhook: strict SSRF policy (no private, loopback or metadata addresses), no redirects |
| `eddi.audit.checkpoints.publish.webhook.auth-header` | `Authorization` | Header that carries the value of `auth-secret` |
| `eddi.audit.checkpoints.publish.webhook.auth-secret` | *(empty)* | The **name** of a [vault secret](secrets-vault.md) (`checkpoint-webhook-auth`, or `tenant/name`) whose value is sent in `auth-header`, for example `Bearer …`. The value is read from the vault at send time and is never in the configuration, a log or the status. Write the name, not `${vault:name}`: in `application.properties` or an environment variable, SmallRye Config reads an unescaped `${vault:name}` as an expression whose default is `name`, so it arrives as the bare name and works by accident; an escaped `$${vault:name}` arrives as a reference and is refused (a name contains no `$`, `{` or `}`). The secret's `allowedHosts` list is not consulted: the value goes to `webhook.url`, as with alert webhooks. Empty: no such header. A name that does not resolve sends nothing |
| `eddi.audit.checkpoints.publish.webhook.timeout` | `PT10S` | Timeout of one call (1 to 60 seconds) |
| `eddi.audit.checkpoints.publish.max-per-run` | `100` | Checkpoints delivered per sink and run at most (1 to 1000). A sink switched on for an existing chain starts at checkpoint 0 and catches up over several runs |

**The log line** is one line of `name=value` pairs, without the 6 KB signature, so a pipeline that cuts long lines still keeps the hash:

```
audit-checkpoint format=eddi-audit-checkpoint-v1 number=41 hash=<64 hex> root=<64 hex> key-id=<64 hex> key-version=1 created=<ms> from=<ms> to=<ms> leaves=<n>
```

`hash` is the SHA-256 of the signed statement: what the next checkpoint names as `previous`, and what the offline verifier's `--head` takes. The line goes to the console (stdout) and the in-memory log buffer of the Manager's log view. It is not written to the `database_logs` table, which keeps `WARN` and above (`eddi.logs.db-persist-min-level`), and a copy there would be no copy outside the deployment anyway. It only helps if your log pipeline ships stdout somewhere a database administrator cannot change it: route the logger `eddi.audit.checkpoint.publication` (shown as `[edd.aud.che.publication]` in the default console format) to an append-only store. Its level is set to `INFO` in `application.properties`, so a root level raised to `WARN` does not silence it; do not lower it. The field names are chosen so EDDI's log redaction leaves the line as it is.

**The webhook** receives one POST per checkpoint:

```json
{"format": "eddi-audit-checkpoint-v1", "number": 41, "hash": "<64 hex>", "statement": "eddi-audit-checkpoint-v1\nnumber=41\n…",
 "signature": "<Base64 ML-DSA-87>", "algorithm": "ML-DSA-87", "keyId": "<64 hex>", "keyVersion": 1}
```

with `Idempotency-Key: eddi-audit-checkpoint-<number>-<hash>` (a checkpoint signed again under a deleted number has another hash, so it is another key) and `X-Eddi-Checkpoint-Number`. The body is not signed separately: the statement is signed with the checkpoint key, so a receiver that has pinned the public key can verify each POST on its own and store it. Any `2xx` answer counts as delivered; the answer body is never read.

**What is sent, and when.** At the end of a checkpoint run (scheduled or `POST /auditstore/checkpoints`), after every run that starts: one that writes a checkpoint, finds nothing to do, loses the race to another node or fails. Not when checkpoints are switched off, and not for a run refused as `BUSY` because one is already running on this node (that one publishes), the checkpoints not yet delivered are read back from the store in number order. Each must verify now: its signature under this deployment's key and its chain to the one before. The first one that does not verify, or that a sink does not accept, stops that sink until the next run, which starts there again. Delivery is at least once: a receiver may see a number twice, and should keep the first copy and flag a second copy with another hash. A failed delivery never fails the run and never touches the ledger. A `POST /auditstore/checkpoints` answers after the pass, so with a webhook it can take up to `max-per-run` deliveries, about a minute plus one webhook timeout longer. The log sink counts a line as delivered only when its logger is enabled at `INFO`.

**The delivery state is a queue, not evidence.** For each sink and number EDDI stores the hash it delivered (collection or table `audit_checkpoint_publications`). It is not part of any signed statement, it is never counted as coverage, and it lives in the same database a writer could change. Its one other use is an alarm: when a delivered number is gone from the checkpoint store, or holds a checkpoint with another hash (deleted and signed again), each run logs a warning naming the numbers and counts `eddi_audit_checkpoint_publications_total{outcome="superseded"}`, and the checkpoints now stored are delivered from there; the delivery records above that point are dropped, so a capped pass (`max-per-run`) continues after what it replayed instead of starting over. The alarm looks back from the newest delivery (at most 1,000 numbers) for one the store still holds unchanged: it covers the newest deliveries, and a checkpoint deleted from the middle of a chain below a later intact one is not reported here, only by an auditor's offline verification of the export. The delivery state is kept per sink, not per receiving archive: after pointing the webhook at a new receiver, delete that sink's rows in `audit_checkpoint_publications` so the whole chain is sent to it, and do not let old and new instances run side by side against the same database. Someone who can write to the database can also edit this state to stop deliveries; what they cannot change is what the receiver already holds. Compare the receiver's newest number and hash with the deployment (`--head` below).

`GET /auditstore/checkpoints/status` lists, per sink, whether it is on, the newest number delivered and when, and the last problem this node saw. The Manager's **Audit Trail** page shows the same to an administrator. The metric `eddi_audit_checkpoint_publications_total{sink, outcome}` counts `delivered`, `failed` (the sink did not accept it), `refused` (a checkpoint that does not verify, a gap in the stored chain, or the vault unreachable so the signature could not be checked; the status names which) and `superseded`. Alert on anything but `delivered`.

### Verifying without EDDI

[`tools/audit-checkpoint-verifier/VerifyAuditCheckpoints.java`](../tools/audit-checkpoint-verifier/README.md) is a single-file program that needs a JDK 25 or later and nothing else:

```bash
java VerifyAuditCheckpoints.java fetch  --url https://eddi.example.com --out export --ledger-conversation <id>
java VerifyAuditCheckpoints.java verify --dir export --key checkpoint-key-v1.pem --head 41:<hash> --ledger
```

`fetch` downloads the checkpoints, their leaves and (optionally) ledger rows through the endpoints above, with a bearer token from `EDDI_TOKEN`. `verify` trusts only the public key file(s) you pinned and the `key-id` inside each statement, never the deployment's `/keys` answer. It checks every statement against its fields, the ML-DSA-87 signature, the `previous` chain from checkpoint 0 without gaps, the joining windows and the root over the exported leaves. `--head <number>:<hash>` (the newest checkpoint your log archive or webhook receiver holds) fails an export that does not contain it or ends before it; **without it, the removal of the newest checkpoints cannot be detected**. `--ledger` recomputes the leaves from exported ledger rows, accepting a GDPR erasure exactly as described above, and reports leaves whose row was not exported as not checked. An exported row inside a signed window that no checkpoint lists is reported as `UNCOVERED` and counted in the `RESULT` line, not failed, as `uncoveredEntries` is above: it arrived later than the look-back or was inserted afterwards (see [What the window means](#format-version-1)). Exit code `0` means every check passed.

It proves that the entries' ids, chain positions, HMACs and agent signatures existed when each checkpoint was signed, under the pinned key. It does not prove the entries' content (that needs the HMAC key, `/auditstore/verify`) or when a checkpoint was really made (the receiver's own copy does). Any other FIPS 204 implementation (OpenSSL 3.5 or later, for example) can check the signatures with the format above.

### One writer in a cluster

**A writer verifies the newest checkpoint before it continues the chain.** It checks the signature and that the window does not end later than its own clock allows (two minutes of tolerance). If the newest row does not verify, or was signed by a node whose clock runs ahead, the run fails with a message that says which, and nothing is written. A window that ends in the future would otherwise close a period whose entries have not been written yet; they would then never be covered. Fix the clocks, wait until they have passed the window's end, and cover the entries written in between with `POST /auditstore/checkpoints?lookback=`.

The `audit-checkpoints` schedule is claimed by one node per fire, like every schedule. That is a lease, and two nodes can still end up running at once (a duplicate schedule after a simultaneous first start, a manual `POST` during a scheduled run). What guarantees a single chain is the store: a checkpoint's `number` is its primary key (`_id` in MongoDB, `PRIMARY KEY` in PostgreSQL). Each writer stores its leaves under a fresh attempt id, then inserts the checkpoint; of several writers of the same number exactly one insert succeeds, and the others discard their leaves and report `LOST_RACE`. Their entries are covered by the next run. Leaves of an attempt that never committed (a node that died in between) belong to no checkpoint and are ignored.

### Checkpoint storage

| | MongoDB | PostgreSQL |
| --- | --- | --- |
| Checkpoints | `audit_checkpoints`, `_id` = number | `audit_checkpoints`, primary key `number` |
| Leaves | `audit_checkpoint_leaves`, one document per leaf | `audit_checkpoint_leaves`, primary key `(checkpoint_id, leaf_index)` |
| Publication state | `audit_checkpoint_publications`, `_id` = `<sink>:<number>` | `audit_checkpoint_publications`, primary key `(sink, number)` |

Both are created on first use. A committed checkpoint and its leaves are never updated or deleted. The one delete EDDI performs removes the leaves of an attempt that lost its commit to another node. Leaves of an attempt that never reached its commit, because the node died in between, stay in the table: they belong to no checkpoint, cover nothing, and nothing collects them yet. A leaf is about 200 bytes; a checkpoint about 6.5 KB, most of it the 4,627-byte signature. They are not part of a GDPR erasure or export: they hold entry ids and hashes, no personal data.

### Next steps

Not built yet:

- **A transparency-log sink**: publishing each root to a public, append-only log, which would also attest *when* a checkpoint existed.
- **Key lifecycle tooling** beyond the version number: scheduled rotation, an audited record of each rotation.

## Secret Redaction

All string values in audit entries pass through the `SecretRedactionFilter` before storage. Patterns redacted include (not an exhaustive list; the filter also covers further provider key formats, JWTs, Basic auth and connection strings):

- OpenAI API keys (`sk-...`)
- Anthropic API keys (`sk-ant-...`)
- Bearer tokens (JWTs and opaque tokens)
- Generic API key patterns (`apikey=...`, `token=...`, etc.)

A `${vault:...}` reference is deliberately **not** redacted: it is a pointer to a secret, not a secret, and the key name it carries is ordinary configuration. Leaving it legible keeps a `<REDACTED>` marker meaning what it is designed to mean — that a value embedded a secret *literal*. A resolved secret does not look like a reference and is caught by the rules above, and `${vault:key}SECRET-TAIL` is redacted as a whole rather than treated as a bare reference.

Redaction is applied recursively to nested maps and lists.

## Failure Handling

If a database write fails, entries are **re-queued** for the next flush cycle. After 3 consecutive failures, the batch is dropped from the queue and written to a **dead-letter sink** — NATS JetStream (subject `eddi.<prefix>.dlq.audit`) when a connection is available, otherwise the JSONL file at `eddi.audit.dead-letter-path`.

**One entry the database refuses does not take its batch down.** When a batch write fails, the ledger retries the entries one by one and tells the two kinds of failure apart by what the store said, not by counting: a refusal of *this entry's content* (a PostgreSQL SQLState in class 22 or 23, a JSON/BSON serialisation failure, a MongoDB write error for an invalid document) dead-letters that entry alone, with a `reason` in its record, and the rest of the batch is stored (if neither the cluster stream nor the file accepts the record, the entry is held in memory, up to 1,000, and offered to the sink again at the end of every later flush, after that flush's fresh entries, rather than released; one whose erasure rewrite fails stays held and is not offered unredacted, and keeps that erasure owed even after the one-hour erasure mark expires; past that cap, or at shutdown, each lost entry is logged at ERROR with its id, conversation and sequence); anything else (a connection failure, a serialization failure or deadlock, resource exhaustion, an operator intervention such as a shutdown, a timeout, an unclassified exception) is an outage and takes the re-queue path above. A duplicate key on that retry (SQLState 23505, MongoDB 11000) means the entry is already in the store, so it counts as stored. The dead-letter file is written one line at a time with a lenient encoder, so an unpaired surrogate in one payload becomes U+FFFD in that line and cannot lose it or the lines after it; a record whose write fails part-way is cut back off the file (or, when that fails too, the next write starts on a new line), so it cannot run into the record after it, and it is held like any record no sink accepted. A refused entry counts on `eddi_audit_entries_dropped_total` and its chain position is recorded as undelivered, so `/auditstore/verify` reports `INCOMPLETE`, not `BROKEN`. **That record is held in memory only, on the node that wrote the entry, and for at most 10,000 positions**: past that cap a further refused position is not recorded and its gap reads `BROKEN` even before a restart, and after a restart the gap of a refused (or any dead-lettered) entry reads `BROKEN` again. The dead-letter records are then the only evidence of what happened, and they are in one of two places: a record the cluster stream (`eddi.<prefix>.dlq.audit`) accepted is not also written to the file, so look in the stream as well as in `eddi.audit.dead-letter-path`; an entry both refused is in neither: it is held as described above, and if it is lost its id, conversation and sequence are in the ERROR log.

**PostgreSQL cannot store U+0000.** On a PostgreSQL deployment the ledger replaces it (and unpaired surrogates) with U+FFFD in every identifier and every payload string (map keys included) of an entry *before* it is sequenced and signed, so the stored row is what was signed and verifies; the replacement is the function the store itself declares (`IAuditStore.storableText()`) and applies on write. Entries whose conversation ids differ only in such a character share one chain. MongoDB keeps the character as it is. See [Architecture: differences the PostgreSQL boundary hides](architecture.md#differences-the-postgresql-boundary-hides).

**Queue overflow has two outcomes, and only one of them is recoverable.** Both increment `eddi_audit_entries_dropped_total`, so the counter on its own does not say which happened:

| Overflow path | What happens at `eddi.audit.max-queue-size` | Recoverable? |
| ------------- | ------------------------------------------- | ------------ |
| **Re-queue** — a failed batch coming back from the flush retry, or entries the retry budget never reached | Written to the dead-letter sink instead of growing the heap | **Yes** — replay from the sink |
| **Submit** — a fresh entry arriving from the pipeline while the queue is already full | Refused outright: counted and logged at WARN, **not** dead-lettered | **No** — the entry is gone |

The asymmetry is deliberate. A re-queued entry has already consumed its chain position, so discarding it without a record would leave a gap `/auditstore/verify` grades `BROKEN` with nothing to attribute it to — the sink is what makes that gap explicable. A refused submission has not been sequenced yet (`submit()` reserves the queue slot *before* taking a chain position, exactly so a refusal burns no number), so it leaves the chain intact and verify reports nothing at all.

> **A dropped submission is unrecoverable and invisible to chain verification.** `eddi_audit_entries_dropped_total` rising while `/auditstore/verify` still says `INTACT` is the only signal that audit evidence was lost. Alert on the counter; do not treat a clean verify as proof of completeness.

> **A crash between a turn and the next flush loses that turn's audit entry, and with it the only copy of its compiled prompt and model response.** The ledger takes over the two LLM-detail keys once its queue has accepted the turn's entries, and the conversation is then stored without them; queue admission is not storage. Entries still queued when the process dies abruptly (the default window is `eddi.audit.flush-interval-seconds`, plus up to three retries of a failing batch) are lost. A graceful shutdown first tries to write them to the store and sends only what it cannot store to the dead-letter sink (that write can fail too, so it is an attempt, not a guarantee); a crash does neither. A refused or thrown submit is handled separately — the conversation keeps the keys. Shorten the flush interval if that window matters to you. Releasing the keys only after the store confirms the entries would close it and is tracked as follow-up work.
>
> **A turn that recorded a failed task keeps its prompt and response in the stored step.** A failed task's audit entry carries no LLM detail, so the ledger does not own what that task wrote and the conversation is not stripped of it.
>
> **The dead-letter record is the whole entry, and that makes the sink a personal-data location.** It carries the `userId`, the verbatim input and output, the LLM detail and tool calls, plus the entry's own timestamp, sequence, HMAC and agent signature — anything less is not replayable, and without the `sequence` an operator cannot prove which chain positions the ledger itself abandoned, so every self-inflicted gap reads as `BROKEN` rather than `INCOMPLETE`. Secret redaction has already been applied, but user content has not.
>
> The GDPR erasure cascade redacts the ledger and pseudonymizes the database logs; it does **not** touch `eddi.audit.dead-letter-path` or the `eddi.<prefix>.dlq.audit` subject. Give the sink the same access controls, encryption at rest and retention handling as the ledger, and include it in your Art. 17 procedure — see [The audit dead-letter sink holds personal data](gdpr-compliance.md#the-audit-dead-letter-sink-holds-personal-data-and-erasure-does-not-reach-it).
>
> The image creates the default directory (`/opt/eddi/data`) and hands it to the runtime user, and the ledger reports at startup if the configured location is not writable — the sink's unavailability should be discovered before the incident that needs it, not from an error line nested inside the error line reporting the drop.

## Storage

### MongoDB (default)

- Collection: `audit_ledger`
- Indexes: `conversationId`, `(agentId, agentVersion)`, `timestamp` (descending), `userId`, `(userId asc, timestamp desc, _id desc)`, `(conversationId asc, timestamp desc)`, `(conversationId asc, sequence desc)`, `(taskId asc, timestamp desc, _id desc)` — the last one backs the listings of administrative actions and of team library records
- Operations: `insertOne` and `insertMany`, plus the two GDPR erasure mutations — `pseudonymizeByUserId` (an `updateMany` that overwrites `userId`) and `redactEntry` (an `updateOne` per row, conditional on its stored `hmac`, that rewrites `userId`, `input`, `output`, `llmDetail`, `toolCalls`, `hmac` and `agentSignature` — see [GDPR erasure](#gdpr-erasure-redaction-not-deletion)). Nothing else mutates a stored entry, and nothing ever deletes one. Pseudonymisation alone is HMAC-preserving for v3+ rows (the signature covers the identity *token*, which is the same for an identifier and its pseudonym)

#### Building the MongoDB indexes ahead of a deploy

The two on `userId` back the GDPR export and erasure scans, the two `conversationId` compound indexes serve the per-conversation read's filter and sort together (which is what stops large conversations hitting MongoDB's in-memory sort limit) and back `maxSequence`, and `(taskId, timestamp, _id)` — the newest — backs the listings of administrative actions and of team library records. Earlier releases built `(taskId, timestamp)` for the former; it is left in place and no longer needed: once every node runs this release, `db.audit_ledger.dropIndex("taskId_1_timestamp_-1")` removes it.

`AuditStore`'s constructor issues all eight `createIndex` calls synchronously, so on an existing multi-million-document `audit_ledger` the thread that first builds the bean blocks until the new ones are built. The collection stays readable and writable while they build — MongoDB 4.2+ takes the exclusive lock only briefly at the start and end — but the first request that touches the ledger after a deploy waits it out.

To take that wait out of the deploy, build them first:

```javascript
db.audit_ledger.createIndex({ userId: 1 });
db.audit_ledger.createIndex({ userId: 1, timestamp: -1, _id: -1 });
db.audit_ledger.createIndex({ conversationId: 1, timestamp: -1 });
db.audit_ledger.createIndex({ conversationId: 1, sequence: -1 });
db.audit_ledger.createIndex({ taskId: 1, timestamp: -1, _id: -1 });
```

`createIndex` is idempotent for an identical key pattern, so the startup calls then find the indexes already present and return immediately.

### PostgreSQL

- Table: `audit_ledger` (auto-created on first use)
- Hybrid storage: indexed columns (conversation_id, agent_id, agent_version, timestamp) + JSONB for variable data
- Selected at runtime with `eddi.datastore.type=postgres` (default `mongodb`), resolved by `DataStoreProducers.auditStore(...)` — both backends ship in the same image
- Same insert-only contract as MongoDB, with the same two erasure mutations (`UPDATE … WHERE user_id = ?`, and `UPDATE … WHERE id = ? AND hmac IS NOT DISTINCT FROM ?` for a redaction)

#### Upgrading an existing PostgreSQL ledger

`idx_audit_user` on `audit_ledger (user_id)` backs the GDPR export and erasure scans — without it they are sequential scans over the largest never-pruned table in the system — and `idx_audit_task` on `(task_id, created_at DESC)` backs the administrative-action listing.

Both are built **in the background with `CREATE INDEX CONCURRENTLY`**, started once the table exists (on the first audit read or write after the deploy). Audit inserts and reads carry on while they build; until they exist, export, erasure and the listing are slower, not broken. Each build holds a PostgreSQL advisory lock, so replicas starting together do not build the same index twice. An index an interrupted build left `INVALID` is dropped and rebuilt, and a build that ends `INVALID` is retried (after 30 s, 2 min and 10 min); if it still fails, a WARN names the indexes and the next restart tries again. The database role needs `CREATE` on the table, which it already has to create it.

Earlier releases built `idx_audit_user` with a plain `CREATE INDEX` on the audit-writer thread, which blocked audit inserts for the length of the build. To check the result, or to build them yourself ahead of a deploy (the startup build then finds them and does nothing):

```sql
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_audit_user ON audit_ledger (user_id);
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_audit_task ON audit_ledger (task_id, created_at DESC);
SELECT indexrelid::regclass, indisvalid FROM pg_index
 WHERE indexrelid IN ('idx_audit_user'::regclass, 'idx_audit_task'::regclass);
```

## Architecture

```
LifecycleManager                 ConversationService
  |                                |
  | buildAuditEntry()              | setAuditCollector()
  | (per task completion)          | (enriches with environment)
  |                                |
  v                                v
IAuditEntryCollector ---------> AuditLedgerService
                                   |
                                   | 1. scrubSecrets()
                                   | 2. computeHmac()
                                   | 3. queue.offer()
                                   |
                                   v  (every N seconds)
                                IAuditStore.appendBatch()
                                   |
                          +--------+--------+
                          |                 |
                     AuditStore     PostgresAuditStore
                     (MongoDB)        (PostgreSQL)
```
