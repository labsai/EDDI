## 🔒 fix(logging): a credential a provider quotes in its error no longer reaches the log (2027-01-02)

**Repo:** EDDI (`fix/log-credential-scrub-by-value`)

### What changed and why

When a model call failed, `taskErrors` was scrubbed of the call's credentials by value, but the log lines were only
checked for known key shapes. A provider or gateway that quotes a key without such a shape put it in the server log in
clear, and a user with `eddi-viewer` could read it there through MCP `read_agent_logs` on their own conversation
(security review L15 / A3d-3).

- **Every log record is scrubbed by value** in `LogRecordRedactor`, the one place all records pass before the console
  and the captured log: message, parameters, and the exception with its causes and suppressed exceptions.
- **What is known:** the credentials recorded for model and store clients, plus the vault secrets configurations
  reference and the tokens `ConnectionResolver` obtains, each also in its base64, percent, JSON and HTML forms. What a
  user or caller supplies (`scope: "secret"`, `CALLER_SUPPLIED`) is removed from the records of that conversation only,
  also when a model was built with it. The ids records are filtered and erased by are never changed.
- **A resumed turn logs under its conversation's ids**, as every other turn does.
- **Other places that kept raw provider text** are scrubbed as `taskErrors` is: schedule fire logs, the cascade step
  trace and its aggregated error, `gen_ai` spans, Dream, lesson, cadence and convergence-judge results, sub-agent start
  errors and MCP servers' error texts. Dead letters, read by administrators only, are scrubbed as the log is.
- **The error digests** (`taskErrors`, `llm:error:<taskId>`, the failure summary) now find encoded forms as well.
- If the scrub fails, both sinks get a placeholder line instead of the record. The captured log used to drop it.

### Design decisions

- **A process-wide set, not a per-turn context.** A failure surfaces on turn threads, virtual threads, retries and
  background jobs; a process-wide set cannot miss one.
- **Cost does not grow with the number of secrets.** `CredentialValueIndex` indexes a value once, when it is resolved,
  and a record is scanned in one pass with one hash lookup per character. No pattern is built per record.
- **The wide set is for the log and admin-only stores.** In text an author, a model or an end user gets back, a
  replaced guess would confirm somebody else's secret.
- **Bounded by memory,** about 32 MB for each of the two sets; model and store credentials have their own, which nothing
  else can push out. Deleting a secret or erasing a user drops its value on every node.
- **Vaulted names stay readable.** A resolved value that is only letters, `_`, `-`, `.` or only digits is left alone
  below 20 characters, unless a model or store client uses it as its credential. Values under 8 characters are never
  searched for in unrelated records.

Limits are listed in [Secrets Vault → Log Redaction](../secrets-vault.md#log-redaction). Credentials written as literals
into a configuration are not in the set yet.

**Files:** [`CredentialValueIndex.java`](../../src/main/java/ai/labs/eddi/secrets/CredentialValueIndex.java),
[`ResolvedCredentials.java`](../../src/main/java/ai/labs/eddi/secrets/ResolvedCredentials.java),
[`LogRecordRedactor.java`](../../src/main/java/ai/labs/eddi/engine/runtime/LogRecordRedactor.java)
