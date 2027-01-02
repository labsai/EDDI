## 🔒 fix(logging): a credential a provider quotes in its error no longer reaches the log (2027-01-02)

**Repo:** EDDI (`fix/log-credential-scrub-by-value`)

### What changed and why

When a model call failed, `taskErrors` was scrubbed of the call's credentials by value, but the log lines were only
checked for known key shapes. A provider or gateway that quotes a key without such a shape put it in the server log in
clear, and a user with `eddi-viewer` could read it there through MCP `read_agent_logs` on their own conversation
(security review L15 / A3d-3).

- **Every log record is scrubbed by value** in `LogRecordRedactor`, the one place all records pass before the console
  and the captured log: message, parameters, and the exception with its causes and suppressed exceptions.
- **What is known:** the credentials recorded for model and store clients, plus every plaintext `SecretResolver`
  hands out and the tokens `ConnectionResolver` produces, each also in its base64, percent, JSON and HTML forms.
- **Other places that kept raw provider text** use the same scrub: schedule fire logs, dead letters, the cascade step
  trace and its aggregated error, `gen_ai` spans, Dream, lesson, cadence and convergence-judge results, sub-agent start
  errors and MCP servers' error texts.
- **The error digests** (`taskErrors`, `llm:error:<taskId>`, the failure summary) now find encoded forms as well.
- If the scrub fails, both sinks get a placeholder line instead of the record. The captured log used to drop it.

### Design decisions

- **A process-wide set, not a per-turn context.** A failure surfaces on turn threads, virtual threads, retries and
  background jobs; a process-wide set cannot miss one.
- **Cost does not grow with the number of secrets.** `CredentialValueIndex` indexes a value once, when it is resolved,
  and a record is scanned in one pass with one hash lookup per character. No pattern is built per record.
- **Vaulted names stay readable.** A resolved value that is only letters, `_`, `-`, `.` or only digits is left alone
  below 20 characters, unless a model or store client uses it as its credential. Values under 8 characters are never
  searched for in unrelated records.

Limits are listed in [Secrets Vault → Log Redaction](../secrets-vault.md#log-redaction). Credentials written as literals
into a configuration are not in the set yet. Resolved values stay in memory for
up to 24 hours after their last resolution, also after a rotation, deletion or erasure.

**Files:** [`CredentialValueIndex.java`](../../src/main/java/ai/labs/eddi/secrets/CredentialValueIndex.java),
[`ResolvedCredentials.java`](../../src/main/java/ai/labs/eddi/secrets/ResolvedCredentials.java),
[`LogRecordRedactor.java`](../../src/main/java/ai/labs/eddi/engine/runtime/LogRecordRedactor.java)
