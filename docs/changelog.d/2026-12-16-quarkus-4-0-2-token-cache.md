## chore(deps): Quarkus 4.0.2 (2026-12-16)

**Repo:** EDDI (`chore/quarkus-4.0.2-token-cache`)

### What changed and why

- **Quarkus platform 4.0.1 → 4.0.2** ([release notes](https://github.com/quarkusio/quarkus/releases/tag/4.0.2)). No performance entries. What EDDI gains:
  - [#57911](https://github.com/quarkusio/quarkus/issues/57911): HTTP/2 deadlock between `VertxOutputStream`'s lock and the connection monitor when a client resets a stream that a `@RunOnVirtualThread` endpoint is writing. EDDI's streaming endpoints in `RestAgentEngine`, `RestGroupConversation` and `RestOpenAiAdapter` are `@RunOnVirtualThread`.
  - [#59095](https://github.com/quarkusio/quarkus/issues/59095) / [#59169](https://github.com/quarkusio/quarkus/pull/59169): Quarkus REST truncated the request body when an HTTP/2 client sent an empty DATA frame.
  - [#58810](https://github.com/quarkusio/quarkus/issues/58810) / [#59019](https://github.com/quarkusio/quarkus/pull/59019) restore the `http.server.connections` / `http.server.active.connections` / `http.server.bytes.*` meters that stayed at 0 under Vert.x 5, and [#58978](https://github.com/quarkusio/quarkus/issues/58978) / [#58979](https://github.com/quarkusio/quarkus/pull/58979) tag HTTP/2 requests with the path template instead of the raw path. The 4.0.1-vs-3.40 series list in [`metrics.md`](../metrics.md#naming-what-the-exposition-actually-looks-like) was measured on 4.0.1 and needs a fresh scrape; no shipped dashboard reads those series.
  - Worth knowing: [#58878](https://github.com/quarkusio/quarkus/pull/58878) starts one Vert.x event loop (not two) by default on a one-CPU container; [#58919](https://github.com/quarkusio/quarkus/pull/58919) / [#59146](https://github.com/quarkusio/quarkus/pull/59146) change shutdown ordering (main pool after CDI destruction), which touches the graceful drain and `PersistenceModule`'s `@PreDestroy` — covered by the shutdown ITs; [#58936](https://github.com/quarkusio/quarkus/pull/58936) drops LatencyUtils from the BOM.
- **The BOM moved more than Jackson.** Besides Jackson 2.21.8→2.21.9 (EDDI pins 2.23.0 itself) and Jackson 3 3.1.8→3.1.9: Mutiny 3.3.2 and the Vert.x Mutiny bindings 4.1.2, SmallRye Reactive Messaging 5.0.0 (from RC2), Stork 3.0.4, Elasticsearch Java client 9.4.10→9.5.7 as managed by the BOM (EDDI reaches it through `langchain4j-elasticsearch`), Hibernate Search 9.0.0.CR1, pgjdbc 42.7.15. Vert.x core (5.2.3), Netty (4.2.20.Final), Micrometer (1.17.2) and the MongoDB driver (5.14.0) are unchanged.
- **pgjdbc pin 42.7.14 → 42.7.15.** The 4.0.2 BOM manages 42.7.15 ([#58796](https://github.com/quarkusio/quarkus/pull/58796)); EDDI's override would otherwise have held the driver one patch below it.
- **MCP server stays on `3.0.0.Alpha1`** through its own BOM. The 4.0.2 platform `quarkus-mcp-server-bom` now pins 3.0.0.Alpha1 with exactly the same entries, so the pom comment says so; the own BOM is kept so that the 3.0.0 final can be taken before a platform release pins it. Maven Central has 3.0.0.Beta1 (2026-12-15) but no final.
- **Not taken yet: 4.0.2.1.** [#59370](https://github.com/quarkusio/quarkus/pull/59370) ("Reject ambiguous request paths and harden path-based authorization", the 4.0 twin of 3.40.2.1's #59371; advisories GHSA-8hqf-g6p3-2h2f and GHSA-jv3x-2v29-p33q, not public yet) is merged into the 4.0 branch, tagged `4.0.2.1` and on Central as `io.quarkus:quarkus-bom:4.0.2.1`, but `io.quarkus.platform:quarkus-bom:4.0.2.1` was not on Central on 2026-12-16. Bump as soon as it is: it answers 400, before authentication, to paths that become a dot segment, backslash or NUL after matrix-parameter removal or decoding, and to `%2F` combined with matrix parameters.

**Tests:** `mvnw clean compile` and the full unit suite on 4.0.2: 48,063 tests, 0 failures, 1 error, 25 skipped. The one error, `PostgresSubstringSearchIndexesTest.plannedSearchUsesTheIndex` ("The connection attempt failed" to its Testcontainers PostgreSQL, `PostgresTestBase`, during the full run), passes when the class runs alone on both 4.0.2 and 4.0.1, so no test outcome differs between the two. Integration tests were not run (Docker unavailable); run `mvnw verify -DskipITs=false` before merging, with particular attention to the `Postgres*IT` classes (pgjdbc 42.7.15), `McpEndpointIT` / `McpCallsCrudIT` / `McpAuditInterceptionIT`, `RagCrudIT` / `RagIngestionIT` and the cluster ITs (`MongoClusterE2EIT`, `PostgresClusterE2EIT`, `LeaseProtocolIT`). No IT exercises Elasticsearch, Keycloak or the shutdown drain, so for the Elasticsearch client minor bump and the shutdown-ordering change the full CI run plus a live check are the only gate.

**Files:** [`pom.xml`](../../pom.xml)

## perf(auth): OIDC token cache sized for its working set (2026-12-16)

**Repo:** EDDI (`chore/quarkus-4.0.2-token-cache`)

### What changed and why

- **`quarkus.oidc.token-cache.max-size` 1000 → 25000.** A load test with 12,000 concurrently active users (one turn every ~17 s each) spent about 1.3 ms of Keycloak CPU per turn, because most tokens fell outside a 1,000-entry cache and every such request paid a userinfo call.
- **How the quarkus-oidc 4.0.x cache behaves** ([`MemoryCache`](https://github.com/quarkusio/quarkus/blob/4.0.2/extensions/oidc/runtime/src/main/java/io/quarkus/oidc/runtime/MemoryCache.java), [`DefaultTokenIntrospectionUserInfoCache`](https://github.com/quarkusio/quarkus/blob/4.0.2/extensions/oidc/runtime/src/main/java/io/quarkus/oidc/runtime/DefaultTokenIntrospectionUserInfoCache.java)):
  - the key is `tenantId|<whole access token>`, the value the `UserInfo` (its JSON string and the parsed `JsonObject`);
  - when full, `evictIfFull()` removes the oldest entry by insertion order, one at a time. Quarkus 3.40 cleared the whole cache instead (`clearCache()` when `prepareSpaceForNewCacheEntry()` failed); that changed in [f8d5214](https://github.com/quarkusio/quarkus/commit/f8d5214bfb), which 4.0.0 already contains;
  - `get()` does not check an entry's age: the clean-up timer removes entries older than `time-to-live`. An entry therefore lives from the TTL up to the TTL plus one clean-up interval — **3 to 8 minutes** with EDDI's `3M` / `5M`, not "up to 3 minutes" as the comment and the docs said. That is the real session-revocation window; the values are unchanged, the wording is corrected;
  - the userinfo cache is consulted only after the token's signature, expiry and audience were verified (`OidcIdentityProvider#getUserInfoAndCreateIdentity` runs `getUserInfoUni` after the primary token verification), so `max-size` has no security meaning; it is a memory bound.
- **Sizing.** The working set is every token first seen within the entry lifetime. Keycloak's default access-token lifespan is 5 minutes (the shipped realm does not override it), so a user holds about two entries at peak; 12,000 active users need about 24,000. Estimated 3–5 KB per entry (1.5 KB token assumed, plus the userinfo JSON and its parsed form) gives 75–125 MB for a full cache, used only while that many users are active; the default pod limit is 3 Gi. No helm or k8s manifest overrides the key.
- **Platform Operator:** no change. Its prompt and allow-list do not mention the token cache, and the operator reads `security.md` on demand.

**Files:** [`application.properties`](../../src/main/resources/application.properties), [`security.md`](../security.md#configuration-properties), [`upgrading-from-6.4.md`](../upgrading-from-6.4.md)

```decision-log
| 2026-12-16 | OIDC token cache max-size 25000, TTL and clean-up interval unchanged | 12,000-user load test: most tokens missed the 1,000-entry cache, about 1.3 ms Keycloak CPU per turn | Lengthening the TTL (widens the revocation window); shortening the clean-up interval to shrink both memory and the window (left for a separate decision) |
```
## docs(security): MongoDB driver JAVA-6267 is not reachable, no override (2026-12-16)

**Repo:** EDDI (`chore/quarkus-4.0.2-token-cache`)

### What was checked and why

The Quarkus 4.0.2 BOM still pins the MongoDB Java driver at 5.14.0. Driver [5.16.0](https://github.com/mongodb/mongo-java-driver/releases/tag/r5.16.0) fixes JAVA-6267 / CVE-2026-141347, "Remote code execution via unvalidated discriminator-driven class loading in POJO decoding".

- **What is affected** ([fix commit](https://github.com/mongodb/mongo-java-driver/commit/c0552687e9)): `org.bson.codecs.pojo.DiscriminatorLookup.lookup` ran `Class.forName(discriminator)` (initialising the class) for any `_t` value, without checking that it is a subtype of the expected type. The only caller is `PojoCodecImpl.getCodecFromDocument`, and it consults the lookup only when the class model has discriminators enabled (`@BsonDiscriminator`, `ClassModelBuilder.enableDiscriminator(true)` or a convention that enables it). An attacker needs to plant a document that the application later decodes through such a model.
- **EDDI's client** (`PersistenceModule`): the driver's default registry in 5.14.0 holds no `PojoCodecProvider` (`javap` of `MongoClientSettings.<clinit>`: Value, BsonValue, DBRef, DBObject, Document, Collection, Iterable, Map, GeoJson, GridFSFile, Jsr310, JsonObject, Bson, Expression, `Jep395RecordCodecProvider`, Kotlin, Enum). The record codec rejects `@BsonDiscriminator` outright. EDDI adds Value/BsonValue/Document/Iterable/Map providers and the bson4jackson `JacksonProvider`; none loads classes by name. `src/main` has no `@BsonDiscriminator` and no `PojoCodecProvider`.
- **RAG's MongoDB Atlas store** (`EmbeddingStoreFactory` builds a second client with the default registry): `langchain4j-mongodb-atlas` 1.24.0-beta34 registers a `PojoCodecProvider` for `MongoDbDocument` and `MongoDbMatchedDocument` with default conventions and no discriminator. A probe against the 5.14.0 jars decoded documents carrying `_t` naming a class with a static initialiser, at the top level, inside `metadata` and nested deeper, through that registry and through `Document`: the initialiser never ran. The positive control (an automatic POJO provider and a `@BsonDiscriminator` model) ran it.
- **The quarkus-mongodb-client extension's own client** would use an automatic POJO provider, but enables discriminators only for `@BsonDiscriminator` classes found at build time (none), and EDDI never injects that client.

Not reachable, so the driver is not overridden. Once GitHub's advisory database or Trivy lists the CVE, the image scan will flag `org.mongodb:bson` 5.14.0 regardless; then pin every `org.mongodb` artifact (including `bson-record-codec`) to the latest 5.x, or take the Quarkus release that moves the BOM. On 2026-12-16 the advisory database had no entry for it.
