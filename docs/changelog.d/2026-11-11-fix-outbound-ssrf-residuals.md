## 🔒 fix(security): outbound and SSRF residuals — OpenAPI $refs, agent-call marker, crawler scope (2026-11-11)

**Repo:** EDDI (`fix/outbound-ssrf-residuals`)

### What changed and why

Seven confirmed findings from a security review of the outbound paths.

- **OpenAPI `$ref`s no longer reach swagger-parser's own HTTP client.** Only the top-level spec went through
  `OpenApiSpecFetcher`; every `$ref` was fetched by swagger-parser with a deny-list that misses CGNAT (Alibaba's
  `100.100.100.200`), Azure `168.63.129.16` and OCI `192.0.0.192`, ignores `eddi.security.ssrf-protection.*`,
  re-resolves DNS after its check, follows redirects unchecked and reads without a limit. The new
  `OpenApiRefBundler` fetches every referenced document through `OpenApiSpecFetcher` (same policy per hop, same
  16 MB cap; at most 32 documents, 16 MB together, chains 16 deep, 500,000 nodes written) and inlines the referenced
  nodes, so the parser only ever sees `#/…` refs — checked before parsing. A ref that cannot be fetched refuses the
  spec. Recursion across remote documents is cut with an empty schema; textual `$id`s are dropped. The parser
  also resolves discriminator `mapping` values (not `$ref`s): in the root spec a mapping value outside the document
  is refused; in a referenced document an external mapping target is fetched through `OpenApiSpecFetcher` like a
  `$ref`, its schema moved into the root's `components.schemas` and the mapping rewritten to it. As a backstop that does
  not depend on that enumeration, the parser runs with `setRemoteRefBlockList(List.of("*"))`: its
  `PermittedUrlsChecker` refuses every host from the deny list before any DNS lookup.
- **Agent-originated requests are marked where the caller's token is released.** `${caller:token}` is released to the
  origin the caller addressed — usually the public hostname — but `AgentCallMarker` only marked loopback,
  `eddi.self.base-url` and `eddi.hitl.oversight.self-hosts`. Now a request carrying a released caller token is
  always marked (httpcalls and MCP servers), and a target on the caller's origin counts as self.
- **HITL decisions refuse the marker.** `AgentOriginatedRequestFilter` (and `OversightWriteGuard` for approved tool
  calls) now also guard `POST /agents/{id}/resume[/stream]` and `POST /groups/{id}/conversations/{id}/approve[/stream]`
  and `/human-input`: a prompt-injected agent could resume another pause as the approver it was talking to, and the
  verdict counted as human evidence toward earned autonomy. Added as separate patterns so the spend-control PR
  that extends the existing ones merges cleanly. Paths are canonicalized (case, matrix parameters, repeated
  slashes) before matching. The MCP tools `resume_conversation`, `approve_group_phase` and
  `submit_group_human_input` refuse a marked `/mcp` request through the shared `AgentOriginatedRequests` helper,
  which reads the header from the `CurrentVertxRequest` quarkus-mcp-server sets for each message. Decision paths
  are matched segment by segment (`AgentOriginatedRequests.isDecisionPath` / `containsDecisionPath`), not by a
  regex: the earlier pattern's two open-ended id groups backtracked polynomially on a caller-chosen path of
  repeated `a/conversations/` (CodeQL `java/polynomial-redos`).
- **Startup WARN with a forward proxy and SSRF protection both on**: the proxy resolves targets itself, so it must
  enforce the egress deny list. Routing unchanged.
- **Crawler `maxBytesPerPage` capped at 50 MB** (validated; stored values and `CrawlRequest` clamped).
- **Crawler scope reads one canonical path.** Encoded dot segments (`%2e%2e`, `..;`) are resolved before the prefix,
  exclude and robots checks; a path with an encoded `/` or `\` is out of scope. Same-site scope now also requires
  the seed's scheme and port (an http seed may follow its host's https on the default port).
- **`AttachmentForwarder`'s image-URL fast path** runs the same `validateUrl` as the download path.
- **`HtmlToMarkdownConverter`** keeps only `http`, `https` and `mailto` destinations (at most 2048 chars), drops
  link targets it cannot resolve, and routes image `src` through `asDestination`.

### Review follow-ups

- **Decision paths are judged raw as well as decoded**: a matrix value with an encoded slash (`approve;x=%2Fzzz`)
  made the decoded path end in `zzz` while the router served `approve`. The filter now also reads the raw path,
  strips matrix parameters per raw segment before decoding, and refuses when either reading is a decision path.
  The raw path comes from the request URI, not `UriInfo.getPath(false)`: RESTEasy Reactive throws from that on
  every call, which answered 400 to every request (`/manage` and all store writes included) until the filter read
  the path only for marked writes, and from the request URI.
- **Every MCP request to this deployment is marked**, whatever its credential (static key, connection, none), not
  only one carrying `${caller:token}`.
- **OpenAPI bundling**: the output is capped at 32 M characters while it is written (a shared large value
  referenced many times no longer builds an unbounded string); a relative or `#` `$ref` under an `$id` that
  changes the base is refused instead of resolved against the wrong document; `$ref` siblings are merged keeping
  the stricter bound, the union of `required` and the intersection of `enum` (holder wins otherwise), because
  `OpenApiArgumentSchemas` turns a non-object `allOf` into an untyped schema; redirect aliases no longer count
  twice toward the 32-document cap.
- **Ingestion**: `maxBytesPerPage` above 50 MB is refused on save; an import clamps it to the ceiling before
  validation (see the 2026-12-04 entries below), so older archives still import; a source stored with one runs,
  clamped (`validateStored` on the run paths). Crawl redirect hops are held to the crawl scope before they are
  requested. Adjacent slashes no longer absorb a `..` in the robots/scope path.
- **Uploaded HTML** keeps relative links and images relative again (a real relative reference only: no scheme, no
  authority, no whitespace), as `HtmlDocumentExtractor` documents.
- **Attachments**: an image URL refused by validation now leaves the model a generic note, like a failed download.
### Second review round

- **Crawl redirect hops keep the policy's checks**: the crawler's scope check is now an `additionalHopCheck` on
  `OutboundRequest`, run after the SSRF policy's hop check. A `hopValidator` replaced that check and dropped the
  connected-peer check for the hop (the DNS-rebinding guard on the Vert.x engine); `hopValidator` keeps its
  replacing meaning for the callers that need it.
- **One served path for scope**: a redirect hop is checked as it will be requested, and page identities use the
  served path too (`/docs/%2e/../private` is `/private`, not `URI.normalize()`'s `/docs/private`). A path with `;`
  parameters is judged as written and with them dropped, for the prefix, `excludePatterns` and robots.txt.
- **OpenAPI literal data**: a `$ref` inside `example`, `default`, `const`, `enum`, an Example `value`, a JSON Schema
  `examples` array or an `x-` extension is copied as a value and never fetched; keys of name maps (`properties`,
  `schemas`, `responses`, ...) are names, so a property called `example` is still a schema.
  The Paths, Responses (of an operation) and Callback Objects hold names plus `x-` extensions: there an `x-`
  key is data, while in a pure name map (`components.schemas`, `properties`) it is a name and still resolved.
- **Discriminator mappings in referenced documents** are rewritten: each mapped schema is moved into the root's
  `components.schemas` (renamed on a clash) and the mapping value points at it.
- **Enum intersection** is indexed (linear), keeping the holder's order.
- **An `$id` above a referenced fragment** sets the fragment's base too: a relative `$ref` under it is refused, as
  under the fragment's own `$id`. **`properties` beside a `$ref`** are united with the target's (a property both
  define is merged the same way), so the target's properties, and its `required` entries for them, survive.
- **Markdown destinations** with an embedded line ending or control character are dropped.
### Third review round

- **Callback Reference Objects** (`callbacks.onEvent: {$ref: ...}`, in an operation or `components.callbacks`) are
  followed; a Callback Object's `x-` extensions stay data. Relocated schema names use a counter per stem, so many
  mappings sharing one name are allocated in linear time. Merging `properties` beside a `$ref` builds new containers that share
  the unchanged subtrees instead of deep-copying them, so a large literal referenced many times is not duplicated on
  the heap before the output cap runs. `additionalProperties` beside a `$ref` is merged as a constraint: `false` on
  either side wins, a schema beats `true`, two schemas are merged. The argument converter reads an OpenAPI 3.1 boolean
  schema: `additionalProperties: false` arrives as one, and was reported as `true`. A property only one side of the
  merge declares is governed by the other side's `additionalProperties` (allOf): `false` drops it, or refuses the
  spec when it is required; a schema is merged into it. `patternProperties` are not evaluated (ECMA regexes from an
  untrusted spec: backtracking and dialect risk); a side with them is taken to match nothing, which errs toward the
  stricter contract, and a required property it would forbid is refused saying so. A 3.1 boolean property schema meets an
  `additionalProperties` schema as `true` = `{}` (it takes that schema) or `false` (kept, so the property stays forbidden
  rather than falling under that schema; refused when required; the argument contract leaves such a property out and
  closes with `additionalProperties: false`, the stricter direction; a 3.0 document, which has no boolean schemas and
  whose parser drops one, gets `false` written as `{"not": {}}`), and
  `required` is read into a set once per merge, so the check is linear.
- **Crawl scope**: an ambiguous path (an encoded `/` or `\`) keeps its raw form through canonicalization instead of
  a normalized one that a scope check would approve; the URL that will be fetched is scope-checked too, for links and
  sitemap entries. The parameter-preserving path reading resolves only complete dot segments (`..;` is a segment to
  nginx), and the parameter-free reading merges a segment that is only a parameter (`/docs/;x=1/../private`).
- **Markdown destinations**: a backslash is percent-encoded, so `a\()x` cannot escape a parenthesis and end the link
  early.
### Design decisions

- Inline-and-bundle rather than refusing remote refs: multi-file specs keep working, and no new property is needed.
- The http→https upgrade exception in crawl scope: nearly every http site redirects to https, and refusing it would
  make an http seed crawl nothing after the redirect.
- Group `/cancel` and agent `/cancel` are not guarded: they stop work, they do not record an approval.

**Files:** [`OpenApiRefBundler.java`](../../src/main/java/ai/labs/eddi/engine/mcp/OpenApiRefBundler.java),
[`McpApiToolBuilder.java`](../../src/main/java/ai/labs/eddi/engine/mcp/McpApiToolBuilder.java),
[`AgentCallMarker.java`](../../src/main/java/ai/labs/eddi/engine/hitl/oversight/AgentCallMarker.java),
[`AgentOriginatedRequestFilter.java`](../../src/main/java/ai/labs/eddi/engine/hitl/oversight/rest/AgentOriginatedRequestFilter.java),
[`OversightWriteGuard.java`](../../src/main/java/ai/labs/eddi/engine/hitl/oversight/OversightWriteGuard.java),
[`ApiCallExecutor.java`](../../src/main/java/ai/labs/eddi/modules/apicalls/impl/ApiCallExecutor.java),
[`McpToolProviderManager.java`](../../src/main/java/ai/labs/eddi/modules/llm/impl/McpToolProviderManager.java),
[`OutboundHttp.java`](../../src/main/java/ai/labs/eddi/engine/httpclient/outbound/OutboundHttp.java),
[`CrawlUrls.java`](../../src/main/java/ai/labs/eddi/modules/ingestion/crawl/CrawlUrls.java),
[`WebCrawler.java`](../../src/main/java/ai/labs/eddi/modules/ingestion/crawl/WebCrawler.java),
[`IngestionSource.java`](../../src/main/java/ai/labs/eddi/configs/rag/model/IngestionSource.java),
[`AttachmentForwarder.java`](../../src/main/java/ai/labs/eddi/modules/llm/impl/AttachmentForwarder.java),
[`HtmlToMarkdownConverter.java`](../../src/main/java/ai/labs/eddi/modules/ingestion/HtmlToMarkdownConverter.java);
docs: [`security.md`](../security.md), [`hitl-oversight.md`](../hitl-oversight.md), [`rag.md`](../rag.md).

### Review follow-ups (CodeRabbit, 2026-11-12 review)

- **A property both sides declare intersects boolean schemas**: `true` keeps the other side's schema,
  `false` stays forbidden (before, `p: true` replaced `p: {type: string}`).
- **Disjoint enums are refused** ("no value can satisfy both") instead of becoming an empty enum that the
  argument converter drops, which left the argument unrestricted.
- **The aggregate 16 MB cap counts downloaded bytes** (`FetchedSpec.bytes`), not UTF-16 characters.
- **A referenced document's reference preflight walks its structure only**, as the bundler does, so a
  `$ref` inside an `example` payload no longer refuses the import; a structural unsupported reference
  still does.
- **`not: {minimum: 0}` is no longer read as `false`**: a negated schema counts as empty only when it
  serializes to `{}`, not when a fixed list of getters is null.
- **A forbidden property no longer makes a required additional key unsendable**: when the contract is
  closed, a required key that only `additionalProperties` (a schema, `true` or absent) admitted is
  declared explicitly under that schema.
- Docs: the crawler's `sameSiteOnly` port examples match `isSameSchemeAndPort`, and robots.txt and
  sitemap redirects are named as outside the page-redirect scope check (`rag.md`); inline specs need
  absolute external references, and the forward-proxy row names the post-exchange recheck correctly
  (`security.md`).
- Kept, not changed: a sibling beside a `$ref` is still merged in OpenAPI 3.0 documents too, although
  3.0 says a Reference Object's siblings are ignored, and `expressBooleanPropertySchemasFor30` exists
  to carry such merges through 3.0. What the merge combines: numeric bounds keep the stricter value
  (a 3.0 `maximum`/`minimum` together with its `exclusiveMaximum`/`exclusiveMinimum` flag),
  `required` and `properties` take the union, `enum` the values both allow, `additionalProperties`
  the stricter of the two. Every other keyword both sides set - `type`, `format`, `pattern`,
  `description` among them - takes the sibling's value, the author's local refinement; so a sibling
  `type: integer` beside a referenced `type: string` replaces it, and the merge does not only narrow.
- **A name one `allOf` part forbids stays forbidden** (the 2026-11-25 review's outside-diff finding):
  the names a part forbids (property schema `false`, through component references and nested `allOf`)
  are removed from the merged object, from its `required`, and the merge is closed; before, another
  part's `true` reopened it and a part declaring the same name made it sendable. Only forbidden names
  are removed: a part closed by an explicit `additionalProperties: false` does not strip the other
  parts' properties.
- **2026-11-28 review**: a closed `allOf` merge keeps a required key that no part declares and only
  the requiring part's `additionalProperties` admits, declared under that schema (a part whose
  `additionalProperties` is `false` still never admits it); a `$ref` whose target is the boolean schema
  `true` keeps its sibling keywords instead of admitting every value; and enum intersection compares
  values under JSON Schema equality (`1` and `1.0` are one value, also inside array and object values),
  so a numerically equal pair is no longer refused as disjoint. `additionalProperties: {"not": {}}` (the
  OpenAPI 3.0 spelling of `false`) is read as `false` by the argument converter, both for a required
  undeclared key and for the contract's own `additionalProperties`; it used to convert to an untyped
  schema that accepted any value.
- **2026-12-01 review** (after the merge of `main` on 2026-12-02): a downloaded root spec is checked
  over its structure, as every referenced document already was, so a `$ref`-shaped `example` value no
  longer refuses it (a structural `file:` reference still does; an inline spec keeps the raw-text gate
  and the full decoded walk). A Link Object's `parameters` and `requestBody` are literal payloads in
  every traversal pass; a Link Reference Object is still followed. A query-only reference
  (`?part=pet#/Pet`) keeps the base document's path; `URI.resolve` dropped its last segment. A 3.0
  `maximum`/`minimum` is merged together with its exclusivity flag (equal numbers stay exclusive when
  either side is). `not: true` is a forbidden property schema. In an `allOf`, a name one part requires
  stays required when another part declares it; a required key synthesized from several parts'
  `additionalProperties` meets all of them, whatever the part order, and is left out of the closed
  contract when they contradict. A link whose destination is refused keeps its label's Markdown
  characters escaped. A redirect the crawl's scope refuses before it is requested is counted as
  skipped, like a redirect whose final URL lands out of scope, instead of a transport failure that
  marked the page unreachable and kept it.
- **2026-12-03 review**: a Link Object reached through a Link Reference Object (in a referenced
  document, or as a whole referenced document) keeps its `parameters` and `requestBody` as data; the
  downloaded-document checks now run on each referenced node in the context it is read in, not on the
  referenced document from its root. A discriminator `mapping` key is a label (`"$ref"` included); its
  values are still checked. An empty `$ref` is the current document, not its directory. `not: {...}`
  holding only annotations (`description`, `title`, `x-`...) is a forbidden property schema. In an
  `allOf`, every part's typed `additionalProperties` limits a synthesized required key that part does
  not declare, whether or not that part requires it; two item schemas no element satisfies leave a
  required array as `maxItems: 0` instead of dropping it, unless an item is required. A crawled page
  cut at the per-page cap marks link discovery incomplete, so pages linked only past the cut are not
  reconciled as missing.
- **2026-12-03 review of `df23cfde53`**: only a cut page whose links the crawl follows marks
  discovery incomplete (`docs/rag.md` now says so; a page at `maxDepth` does not), and a page cut at
  the per-page cap stores no ETag or Last-Modified, so a later 304 cannot keep the fragment after the
  cap is raised: the next run requests it again unconditionally, still capped at `maxBytesPerPage`.
- **2026-12-04, self-review residuals**: the self-ungating guard reads the decision paths from the URI
  as it is sent as well as decoded (`AgentOriginatedRequests.rawUriContainsDecisionPath`): the path
  ends at the first literal `?` or `#` and is decoded only then. Decoded first, an encoded `%3F` or
  `%23` ended it early, so `/agents/x%3F/../c1/resume` was read as `/agents/x` while a server resolving
  the dot segment served `/agents/c1/resume`. The check only adds refusals. A same-site crawl from an
  https seed fetches the site's `http://` links (and sitemap entries) on the default port over https
  from its own server (`CrawlUrls.upgradeToSeedScheme`); the new scheme check dropped them, and with
  them every page the site only links that way, which a later run then reconciled as missing. An
  archive whose ingestion source has a `maxBytesPerPage` above the 50 MiB ceiling is imported with the
  value lowered to the ceiling (logged), as chunk settings already are, instead of failing the import.
- **2026-12-04 review of `5cc084b8f5`**: the scheme upgrade drops the whole explicit port
  (`http://host:0080/a` became `https://host:0/a`, out of scope), and runs after a link or sitemap
  entry is encoded, not before: its URI parse refused a raw space, so `http://host/my doc.html` stayed
  on http and was dropped. Every knowledge-base write of an import or upgrade
  (`RestImportService.updateRagClamped`) clamps chunk settings and `maxBytesPerPage` before the REST
  store validates them: the upgrade path did not, so an older archive failed there, and a failed
  merge's rollback, writing back a document stored above the ceiling, was refused and left the
  archive's version in place. The clamped values are the ones the source already ran with; new input
  above the ceiling is still refused.
- **2026-12-06 review of `26c9a15dd2`** (after the merge of `main`): `security.md` qualifies two
  `$ref` statements. The union of `properties` in a sibling merge stops at either side's
  `additionalProperties` (a property only the other side declares is dropped where it is `false`, and
  refuses the spec if required), and a literal `$ref` in an inline spec is kept only when it is internal
  or an absolute `http(s)` URL, since the editor's own document is checked over every object before
  bundling. A knowledge base an upgrade creates (`UpgradeExecutor.createExtension`) has a
  `maxBytesPerPage` above the 50 MiB ceiling lowered to it, as the import and the upgrade's update path
  already did. A page cut at the per-page cap whose prefix converts to nothing no longer withdraws its
  earlier chunks under `visibleTextOnly`: the visible text may lie past the cut, so it is skipped and
  keeps reconciliation's grace period, like any empty conversion.
