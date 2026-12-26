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
