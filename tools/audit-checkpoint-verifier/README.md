# Audit checkpoint verifier

`VerifyAuditCheckpoints.java` checks an export of EDDI's [audit checkpoints](../../docs/audit-ledger.md#checkpoints) without EDDI. It is one Java source file that needs a JDK 25 or later (ML-DSA and SHA-256 are in the JDK) and nothing else: no build, no Jackson, no Bouncy Castle.

```bash
# 1. Download the checkpoints (and optionally ledger rows) through the existing REST endpoints.
export EDDI_TOKEN=…            # a bearer token with the eddi-admin role; not needed when auth is off
java VerifyAuditCheckpoints.java fetch --url https://eddi.example.com --out export \
     --ledger-conversation 6750f1… --ledger-agent support-agent

# 2. Verify, trusting only the public key you pinned when checkpoints were switched on.
java VerifyAuditCheckpoints.java verify --dir export --key checkpoint-key-v1.pem \
     --head 41:3f0c…e9 --ledger
```

Exit code `0`: every check passed. `1`: a check failed. `2`: wrong arguments or an export that cannot be read (malformed JSON included). Every check is printed as one `PASS`, `FAIL` or `INFO` line, followed by a `RESULT` line that also names what was not checked (`head not checked`, `ledger not checked`, leaves without an exported row).

## What `verify` trusts

Only the files given with `--key` (PEM `-----BEGIN PUBLIC KEY-----` or DER, the X.509 SubjectPublicKeyInfo that `GET /auditstore/checkpoints/keys` serves as `publicKeyPem` and `publicKey`) and the `key-id` inside each signed statement. Pin the key when you switch checkpoints on, and keep it outside the deployment. Give `--key` once per key version if the key was rotated. The `/keys` answer of the deployment is never read: a deployment whose database or vault is compromised would serve the attacker's key.

The `hash` the deployment served next to each statement is recomputed, not trusted.

## What `verify` checks

For each checkpoint in the export, in number order:

1. The format is `eddi-audit-checkpoint-v1` and the algorithm `ML-DSA-87`; anything else fails.
2. The statement re-rendered from the checkpoint's fields is byte for byte the statement text in the export.
3. Its `key-id` is the SHA-256 of a pinned key's SubjectPublicKeyInfo, and the ML-DSA-87 signature verifies under that key.
4. The chain: the export starts at checkpoint 0 (`previous` all zeros, `from` 0), has no gap, each `previous` is the SHA-256 of the statement before it, and each window starts where the previous one ended.
5. The leaf list is complete and in order (indices 0 to `leaves - 1`, of this checkpoint's id) and its RFC 6962 Merkle root is the signed `root`.

Then, optionally:

- **`--head <number>:<hash>`**: the newest checkpoint published outside the deployment, from the log line (`number=… hash=…`) or the webhook receiver. Fails when the export does not contain that checkpoint with that hash, or ends before it. **Without it, the removal of the newest checkpoints cannot be detected**, because nothing after them names them; the report says so.
- **`--ledger`**: recomputes each leaf from the exported ledger rows (directory `ledger/`). A row matches its leaf as it is, or as redacted after the checkpoint when it has exactly the shape a GDPR erasure leaves (the `gdprRedaction` marker is all of `input`; `output`, `llmDetail` and `toolCalls` are gone) and the marker's `originalHmac` with the leaf's stored signature digest gives the leaf hash. Anything else fails. Leaves whose row is not in the export are reported as not checked, never as passed, and counted in the `RESULT` line; if no exported row matches any leaf, the step fails rather than pass on nothing. An exported row that is a leaf of no checkpoint but whose `timestamp` lies inside a signed window is reported as `UNCOVERED`, with its id, timestamp and window, and counted in the `RESULT` line; it does not fail the run, exactly as EDDI's own verification counts it in `uncoveredEntries` without making the checkpoint invalid. It reached the ledger after its window was closed (later than the look-back), or it was inserted afterwards; the checkpoints cannot tell which. Rows newer than every window are reported only. This step is separate because the REST API reads ledger rows only by conversation, by agent and for administrative actions: export the ones you need.

## What it does not prove

- A leaf binds an entry's id, conversation, sequence, HMAC and agent signature, not its content. The content is bound by the HMAC, which only the deployment's key can check (`/auditstore/verify`).
- A checkpoint's `created` time is the signing node's clock. A copy received outside the deployment on a known date (the webhook receiver, your log archive) is what proves a checkpoint existed by then.
- A pinned key proves who signed, not that the private key was never stolen. If it may have been, treat checkpoints signed by it after that time as unproven.

## Export layout

`fetch` writes, and `verify` reads:

| Path | Content |
| --- | --- |
| `checkpoints/<number, 12 digits>.json` | `GET /auditstore/checkpoints/{number}` verbatim: `{"checkpoint": {…}, "statement": "…", "hash": "…"}` |
| `checkpoints/<number>.leaves.json` | every page of `GET /auditstore/checkpoints/{number}/leaves`, joined into one array |
| `ledger/*.json` | arrays of ledger rows as `GET /auditstore/{conversationId}`, `/auditstore/agent/{agentId}` and `/auditstore/admin-actions` serve them |
| `fetch.txt` | where and when it was fetched; not evidence |

An export made by other means works as long as it has this layout.

## Why JSON, with a reader of its own

The REST API serves JSON, and an export that keeps the served bytes can be compared with what the deployment answered. The JDK has no JSON parser, so the file carries a small strict one: it fails closed on anything malformed, on duplicate member names, on trailing characters, on lone surrogate escapes, on digits other than ASCII `0`–`9`, and on numbers that do not fit a 64-bit integer where one is expected. A line-oriented format would have needed a conversion step that is itself trusted.

`fetch` uses the JDK's HTTP client, follows no redirects (so the token goes nowhere else) and reads the token from the `EDDI_TOKEN` variable, `--token-env` or `--token-file`, never from the command line. A token is refused over plain `http` unless the host is this machine (`localhost`, `127.0.0.0/8`, `::1`); use an `https` URL.

The tests in `src/test/java/ai/labs/eddi/engine/audit/checkpoint/VerifyAuditCheckpointsToolTest.java` run this file against checkpoints signed by EDDI's own `AuditCheckpointService`, untouched and tampered.
