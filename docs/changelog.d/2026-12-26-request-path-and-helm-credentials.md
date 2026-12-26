## API calls: values in the request path are checked for dot segments (2026-12-26)

**Repo:** EDDI. **Branch:** `fix/request-path-and-helm-credentials`.

### What changed

- A value substituted into the path of an API call is percent-encoded, dots included. The rendered path is now also checked: a segment that contains a value and reads `.` or `..` after decoding once is refused, also when the value brings its own separator (`a/../b`), a `;…` parameter, a blank at the end, a NUL character, a `?` or a `#`, and the request is not sent. RFC 3986 section 6.2.2.2 lets a server decode unreserved characters before it removes dot segments, so encoding alone does not settle how such a segment is read.
- The check covers values put together (`{a}{b}`, `.{a}`) and runs on the rendered path, before `${vars:…}` and `${vault:…}` are resolved. It sits where the path is rendered, which the approval preview, the call itself, retries, `forEach` items and batches share.
- Values such as `6.2.0`, `..name` and `a..b` arrive unchanged. Dot segments written by the author, also in an `{#if}` section, or in a global variable stay allowed.
- The keys of a map (`{#each m}{it.key}{/each}`) are percent-encoded in the path like its values, and `{m.get(k)}` finds a value by the key it gave.
- An LLM tool call gets the refusal as its result and the turn goes on; it is counted in `eddi.httpcalls.tool.argument.refused` with `reason=path`. A call triggered by a behavior rule fails its step like any request that cannot be built; the reason is in the server log, and the task error only says that the call was not sent.
- See [Values in the request path](../httpcalls.md#values-in-the-request-path).

**Files:** [`RenderedPathSegments.java`](../../src/main/java/ai/labs/eddi/modules/apicalls/impl/RenderedPathSegments.java), [`ApiCallExecutor.java`](../../src/main/java/ai/labs/eddi/modules/apicalls/impl/ApiCallExecutor.java), [`ToolArgumentBodyEscaper.java`](../../src/main/java/ai/labs/eddi/modules/apicalls/impl/ToolArgumentBodyEscaper.java).

### Design decisions

- Refused, not rewritten: no spelling of `..` is read as a plain name by every server.
- One round of decoding: the value `%2E%2E` is sent as `%252E%252E` and is the text `%2E%2E` for the server.
- The author's dots and the edges of expressions are marked in the template before it is rendered, so what came from a value is known instead of guessed by comparing texts. Dots written inside an expression (`{id ?: '..'}`) count as the value's.
- An empty value is unchanged (`/agents/{id}` gives `/agents/`). Only literal dots next to an empty value (`.{a}`) count, because the segment that is sent is a dot segment.

## Helm chart 3.3.3: the login of an external PostgreSQL is escaped (2026-12-26)

**Repo:** EDDI. **Branch:** `fix/request-path-and-helm-credentials`.

### What to do after upgrading

| If you run | Do this |
|---|---|
| The chart with `eddi.datastore.externalJdbcUrl`, and `externalJdbcUsername` or `externalJdbcPassword` is written pre-escaped (a backslash as `\\`, or `$${`) | Write the plain value, as PostgreSQL has it, before the upgrade. Otherwise EDDI's database logins fail |
| The same, and one of the two is an expression such as `${NAME}` that EDDI expanded | Write the value itself, or use `eddi.existingSecret`. The chart now treats the text as the login |
| Any other values file | Nothing. A value without a backslash, `${`, a line break or a blank at its start or end renders as before |

### What changed

- `eddi.datastore.externalJdbcUsername` and `externalJdbcPassword` go through `eddi.propertyValue`, the helper that the in-chart PostgreSQL and NATS logins already use. A backslash or `${` in them now reaches EDDI as written. Both stay required.
- The helper now also writes U+0085, U+2028, U+2029 and a blank or tab at the end of a login as `\uXXXX`, for the in-chart logins too. YAML reads the first three as line breaks, and the last got lost in the render.
- `values.yaml` says to put these logins in quotes, because YAML reads an unquoted `12345678` as a number.
- Images up to 6.7.1, the chart's default among them, still change a login that holds `$$` or `\$`, or a backslash together with `${`. `values.yaml` says so: with such an image, use another password or supply the properties file in `eddi.existingSecret`.
- `eddi.vaultMasterKey` is rendered as before, because escaping it would change the effective key of existing installs. `values.yaml` now says to percent-encode special characters in `externalConnectionString`.
- The chart lint in CI renders an external login with special characters.

**Files:** [`secret.yaml`](../../helm/eddi/templates/secret.yaml), [`Chart.yaml`](../../helm/eddi/Chart.yaml), [`values.yaml`](../../helm/eddi/values.yaml), [`ci.yml`](../../.github/workflows/ci.yml).

### Design decisions

- A patch version: the chart keeps a major for a values file that no longer renders, and every values file still renders.

## Approvals: only credential names hide an argument, and one redaction pass per call (2026-12-26)

**Repo:** EDDI. **Branch:** `fix/request-path-and-helm-credentials`.

### What changed

- An approver of a tool call now sees the values of arguments whose name has a credential word but is clearly about something else: `tokenAddress`, `passwordless`, everything below `secretary`, and a number under a token count such as `max_tokens` that holds no other credential word. They were shown as `<REDACTED>`.
- Every other name with a credential word still masks its value (`accessToken`, `api_key`, `passwordHash`, `passwordAdmin`), a `…Url` too, because such addresses often carry a login or a signature, and so does one with letters outside ASCII or with a second credential word (`passwordForTokenAddress`). Values that look like a secret by themselves stay masked under any name.
- This holds in every approval view, the request preview included. Copies that are stored for later (the tool trace of a turn, audit samples, agent test records, recorded request bodies) mask the value under every name with a credential word, as before: nobody decides about them, and they stay. `SecretRedactionFilter.isCredentialFieldName` is unchanged for its other callers.
- `HitlToolCallPreview.shown(call)` returns the shown text, whether the call is too large or malformed to be shown, and why, from one redaction pass. Reading the approval status parsed and redacted each pending call's arguments several times. The results are the same.
- See [pauseDetails shape](../hitl.md#pausedetails-shape).

**Files:** [`JsonArgumentRedactor.java`](../../src/main/java/ai/labs/eddi/secrets/sanitize/JsonArgumentRedactor.java), [`HitlToolCallPreview.java`](../../src/main/java/ai/labs/eddi/engine/hitl/HitlToolCallPreview.java).

### Design decisions

- The words that make a name be about something else (`address`, `name`, `type`, `count` and similar) are a closed list, so an unknown name masks its value. `id` is not on it, because in some products a token id or secret id is the credential.
- The rule only takes masking away where the text filter would not mask either, so the redactor is still never weaker than that filter.
