## API calls: values in the request path are checked for dot segments (2026-12-26)

**Repo:** EDDI. **Branch:** `fix/request-path-and-helm-credentials`.

### What changed

- A value substituted into the path of an API call is percent-encoded, dots included. The rendered path is now also checked: a segment that contains a value and reads `.` or `..` after decoding once is refused, and the request is not sent. RFC 3986 section 6.2.2.2 lets a server decode unreserved characters before it removes dot segments, so encoding alone does not settle how such a segment is read.
- The check covers values put together (`{a}{b}`, `.{a}`) and runs on the final URL, after `${vars:…}` and `${vault:…}`. It sits in `buildRequest`, which the approval preview, the call itself, retries, `forEach` items and batches share.
- Values such as `6.2.0`, `..name` and `a..b` arrive unchanged. Dot segments written by the author or in a global variable stay allowed.
- An LLM tool call gets the refusal as its result and the turn goes on; it is counted in `eddi.httpcalls.tool.argument.refused` with `reason=path`. A call triggered by a behavior rule fails its step like any request that cannot be built.
- See [Values in the request path](../httpcalls.md#values-in-the-request-path).

**Files:** [`RenderedPathSegments.java`](../../src/main/java/ai/labs/eddi/modules/apicalls/impl/RenderedPathSegments.java), [`ApiCallExecutor.java`](../../src/main/java/ai/labs/eddi/modules/apicalls/impl/ApiCallExecutor.java), [`ToolArgumentBodyEscaper.java`](../../src/main/java/ai/labs/eddi/modules/apicalls/impl/ToolArgumentBodyEscaper.java).

### Design decisions

- Refused, not rewritten: no spelling of `..` is read as a plain name by every server.
- One round of decoding: the value `%2E%2E` is sent as `%252E%252E` and is the text `%2E%2E` for the server.
- An empty value is unchanged (`/agents/{id}` gives `/agents/`). Only literal dots next to an empty value (`.{a}`) count, because the segment that is sent is a dot segment.

## Helm chart 3.3.3: the login of an external PostgreSQL is escaped (2026-12-26)

**Repo:** EDDI. **Branch:** `fix/request-path-and-helm-credentials`.

### What to do after upgrading

| If you run | Do this |
|---|---|
| The chart with `eddi.datastore.externalJdbcUrl`, and `externalJdbcUsername` or `externalJdbcPassword` is written pre-escaped (a backslash as `\\`, or `$${`) | Write the plain value, as PostgreSQL has it, before the upgrade. Otherwise EDDI's database logins fail |
| The same, and one of the two is an expression such as `${NAME}` that EDDI expanded | Write the value itself, or use `eddi.existingSecret`. The chart now treats the text as the login |
| Any other values file | Nothing. A value without a backslash, `${`, a line break or a leading blank renders as before |

### What changed

- `eddi.datastore.externalJdbcUsername` and `externalJdbcPassword` go through `eddi.propertyValue`, the helper that the in-chart PostgreSQL and NATS logins already use. A backslash or `${` in them now reaches EDDI as written. Both stay required.
- Images up to 6.7.1 still change a value that holds `$$` or `\$`, or a backslash together with `${`; the helper's comment has the details.
- `eddi.vaultMasterKey` is rendered as before, because escaping it would change the effective key of existing installs. `values.yaml` now says to percent-encode special characters in `externalConnectionString`.
- The chart lint in CI renders an external login with special characters.

**Files:** [`secret.yaml`](../../helm/eddi/templates/secret.yaml), [`Chart.yaml`](../../helm/eddi/Chart.yaml), [`values.yaml`](../../helm/eddi/values.yaml), [`ci.yml`](../../.github/workflows/ci.yml).

### Design decisions

- A patch version: the chart keeps a major for a values file that no longer renders, and every values file still renders.
