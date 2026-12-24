## 🐛 fix(hitl): approvals waiting across an upgrade were refused as "the request changed" (2026-12-24)

**Repo:** EDDI (`fix/hitl-pin-default-user-agent`)

### What was wrong

An approved, pinned `http` tool call is re-resolved before it runs and compared with the SHA-256 fingerprint stored with the pause. The fingerprint covered every header, including the User-Agent EDDI's HTTP client sets by itself, `EDDI.TECHNOLOGY/<version>`. Every release therefore changed the fingerprint, and every such call without a User-Agent of its own that was waiting for approval during an upgrade was refused on resume (`hitl.tool.request_changed`) although the request was the same. Nothing ran, but the approver got a `200`. Found in a live upgrade from 6.7.1.

### What changed and why

- **The default User-Agent is no longer fingerprinted.** The HTTP client reports whether the header is still its own (`IRequest.getDefaultUserAgent`), so this is decided by who set the header, not by what it looks like. A User-Agent configured on the endpoint stays pinned, and so do every other header, the URI, the query and the body. The approver is still shown the default.
- **Pauses stored by 6.7.1 and earlier resume**, as long as the call still resolves to the same request. On a mismatch, `ResolvedRequest.matchesApproved` rebuilds the fingerprint of the current request with the User-Agent recorded in the stored preview, and requires an exact match. It does so only when the current request carries EDDI's default and the recorded value is EDDI's default of some version.

### Design decisions

- The encoding that is hashed did not change, and no format marker was added: a request with a configured User-Agent, and the envelopes of MCP and A2A calls, keep the fingerprint they had. A test pins the encoding to a value computed outside the code base.
- Removing a configured User-Agent that reads exactly like EDDI's default (`EDDI.TECHNOLOGY/6.7.1`) while a call waits is not refused: it cannot be told apart from an upgrade, and only the version EDDI reports differs.
- Some 6.7.1 pauses stay refused because 6.8.0 builds or fingerprints the same configuration differently (caller references, escaped tool arguments, newly redacted headers); `hitl.md` lists them.
- The stored fingerprint is never rewritten, because the plan hash covers it.
- An old pod cannot carry out a decision on a pause raised by a new pod: it hashes its own User-Agent. It refuses, as it did before. [`hitl.md`](../hitl.md#request-pinning--approval-binds-to-a-request-not-a-tool-name) has the table for rolling upgrades and rollbacks.

**Files:** [`ResolvedRequest.java`](../../src/main/java/ai/labs/eddi/modules/apicalls/impl/ResolvedRequest.java), [`ApiCallExecutor.java`](../../src/main/java/ai/labs/eddi/modules/apicalls/impl/ApiCallExecutor.java), [`HttpClientWrapper.java`](../../src/main/java/ai/labs/eddi/engine/httpclient/impl/HttpClientWrapper.java), [`IRequest.java`](../../src/main/java/ai/labs/eddi/engine/httpclient/IRequest.java), [`ToolLoopResumer.java`](../../src/main/java/ai/labs/eddi/modules/llm/impl/ToolLoopResumer.java), [`DefaultUserAgentPinTest.java`](../../src/test/java/ai/labs/eddi/modules/llm/impl/DefaultUserAgentPinTest.java)
