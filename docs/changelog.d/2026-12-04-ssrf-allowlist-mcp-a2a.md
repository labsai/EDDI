## SSRF allow-list now covers MCP servers and A2A peers (2026-12-04)

**Repo / branch:** EDDI, `feat/ssrf-allowlist-mcp-a2a`

**What changed:** with `eddi.security.ssrf-protection.enabled=true`, httpCalls and every `OutboundTargetPolicy` target (LLM and embedding endpoints, vector stores, OpenAPI spec locations, the setup wizard) let an internal host through when it is on `eddi.security.ssrf-protection.allowed-hosts`. MCP servers and A2A peers did not read the list, so an in-cluster MCP server or A2A peer was refused even when it was listed, and the only fix was to turn protection off for the whole deployment. Both clients now honour the list:

- `OutboundTargetPolicy.isAllowListed(String)` is public. It is the one place the list is matched for configured targets, so an entry means the same on every path: `host` matches any port, `host:port` matches only that port (a URL without a port uses its scheme's default), case-insensitive, no wildcards.
- `McpToolProviderManager.validateServerUrl` follows the rule `ApiCallExecutor.checkOutboundTarget` applies. With protection on, a listed server gets `validateUrlSyntax` (http or https, with a host) and `rejectCloudMetadataTarget`. Every other server gets the full `validateUrl` as before. The method also guards every request of the cached transport, which never follows a redirect, so a listed entry admits exactly the configured server.
- `A2AToolProviderManager` checks a URL in one method, `validatePeerUrl`, used for the card fetch and the task call. It sends a listed peer under `SsrfPolicy.METADATA_ONLY` instead of `STRICT`, because the outbound facade otherwise refuses the private address again, both by URL and by the address the connection reached. `METADATA_ONLY` still refuses a metadata or link-local URL, name or connected peer. Redirects stay `NEVER`, and a card can still name only an endpoint on the peer's own origin.
- The policy is field-injected into both managers, the same way as `vaultHostAllowlist`. When the field is null, as in tests that construct a manager directly, the list is empty and the behaviour is the previous strict one.
- Docs: [security.md](../security.md#ssrf-protection--urlvalidationutils), [mcp-client.md](../mcp-client.md), [a2a-protocol.md](../a2a-protocol.md), the `allowed-hosts` row of [configuration-reference.md](../configuration-reference.md), and the comment in `application.properties`.

**Design decisions:**

- **An entry never lifts the cloud metadata refusal.** `169.254.169.254` or `metadata.google.internal` on the list is still refused, as for httpCalls. The metadata service hands out the instance's credentials and is never a real MCP server or A2A peer.
- **No self-origin exception.** `OutboundTargetPolicy.validateUrl` allows EDDI's own origin. The MCP and A2A paths call `isAllowListed` rather than `validateUrl` so they do not gain that exception: to reach EDDI's own `/mcp`, list its address.
- **A listed URL still has to be http(s).** `validateUrlSyntax` runs before the metadata check.
- The Helm chart is unchanged. `main` carries no chart or k8s comment about MCP and A2A ignoring the list; #1400 adds those, and they need updating once both changes are in.

**Verification:** `McpToolProviderManagerGovernanceTest` (new `AllowList` group) and the new `A2AToolProviderManagerAllowListTest`. The A2A test discovers and calls a listed peer on loopback through the real `OutboundHttp` facade with protection on. Unlisted hosts, a `host:port` entry on another port, metadata hosts that are listed and a listed `ftp://` URL are all refused. Mutation-checked locally: the tests fail when the allow-list branch is removed from `validateServerUrl` or `validatePeerUrl`, and when the `validateUrlSyntax` call or the metadata check is dropped from the listed branch. The over-HTTP A2A cases, which also catch `a2aRequest` keeping `STRICT` for a listed peer, bind a loopback socket and run in CI.
