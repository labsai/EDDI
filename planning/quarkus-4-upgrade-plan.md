# Quarkus 4 Upgrade — Analysis and Target-State Plan

> **Revision 2, 2026-12-01.** Written on `origin/main` @ `9d033757f1` (Quarkus platform 3.40.1.2, quarkus-mcp-server 2.0.4). Target: Quarkus platform **4.0.1** (GA 2026-11-25).
> Revision 1 rested on a single `compile` run and a reading of the migration guide. This revision rests on a **trial port**. On that branch:
> - `src/main` compiles on 4.0.1.
> - `src/test` compiles except for 13 set-aside files.
> - The unit suite ran (§3).
>
> Separate probes covered Jackson wire behaviour and Netty 4.2 against the real client libraries. The trial diff is in `planning/quarkus-4-trial.patch` (throwaway quality, not for merging).
>
> **Status (2026-12-02):** the upgrade itself (the P5 row in §6, with the version-independent parts of P2–P4 folded in) is implemented on `feat/quarkus-4`. See `docs/changelog.d/2026-12-02-quarkus-4.md`.
>
> Two decisions changed during implementation, and the sections below are updated to match:
> - **REST mapper:** EDDI adds a lowest-priority `JsonMapperBuilderCustomizer` and keeps Quarkus' bean, instead of replacing the `@DefaultBean`. Replacing it would also drop every other extension's customizers.
> - **Telemetry transport:** EDDI keeps OTLP **gRPC on 4317**, stated explicitly, rather than moving to `http/protobuf` on 4318. Operators' existing endpoints would break.
>
> Still open: `@DefaultBean` → `@Reserve`, Jackson 3 for EDDI code, and `httpcalls` onto `OutboundHttp`.
>
> **Blocker found by the real build (2026-12-02), resolved 2026-12-03:**
> - **The blocker:** `quarkus-mcp-server` 2.1.0, which the 4.0.1 platform BOM pins, targets Quarkus 3.40 and fails Quarkus 4 augmentation (`ObjectMapperCustomizer`).
> - **The fix:** the branch uses **3.0.0.Alpha1** (the Quarkus 4 line, quarkiverse/quarkus-mcp-server#1055) through its own BOM. EDDI needed no code change.
> - **A second break the live boot found:** MCP 3.0 uses victools `jsonschema-generator` 5 (Jackson 3). EDDI pinned 4.38, so the app failed at startup with `NoSuchMethodError`. victools moved to 5.0.0, and `JsonSchemaCreator` to Quarkus' Jackson 3 mapper. Its schema output is byte-identical (issue #576 does not affect EDDI's models).
> - **Live verification:** done on MongoDB and PostgreSQL against a 3.40 build. Every REST, MCP and schema response is identical after normalising ids and timestamps. Details are in the changelog fragment.
> - **Remaining before merge:** prefer the 3.0.0 final over an Alpha.

Every claim carries one of these tags:

| Tag | Meaning |
| --- | --- |
| **[trial]** | observed on the trial branch (compile, test run) |
| **[probe]** | observed by running a stand-alone program against the 4.0.1 artifacts |
| **[jar]** | read from the 4.0.1 artifacts with `javap` or from Maven Central metadata |
| **[source]** | read in upstream source or primary docs (URLs in §11) |
| **[inferred]** | reasoned, not yet proven |

---

## 0. In one paragraph

The upgrade is feasible, and the mechanical part is small. On the trial, **`src/main` needed edits in 10 files plus 2 new ones** (§2.1).

The real work is in three places:

1. **The JSON contract.** Quarkus 4 serializes every REST body with Jackson 3. That mapper silently ignores EDDI's Jackson 2 `@JsonSerialize`, and its defaults differ from Jackson 2's.
2. **Silent runtime defaults.** OTLP protocol and port, trace sampling, and a second metrics pipeline all change without a compile error.
3. **Consolidation EDDI was already planning.** The legacy `httpcalls` WebClient stack, and Jackson 2 in EDDI's own code.

**Recommended path:**
- **Pre-work, on 3.40:** do everything that does not need Quarkus 4 first, so that the bump PR is small and boring.
- **The bump:** bump with an explicit, EDDI-owned REST mapper that keeps today's wire format byte for byte.
- **Afterwards:** move EDDI's own code to Jackson 3.

**Target state:**
- one JSON stack, one mapper recipe;
- one outbound HTTP stack on Vert.x 5;
- one metrics pipeline;
- explicit telemetry configuration;
- guard tests that keep it that way.

---

## 1. What revision 1 got wrong or missed

| Revision 1 said | Correction | Tag |
| --- | --- | --- |
| "34 compile errors in 7 files", treated as a floor | Correct as a floor; javac reported errors in waves. `src/main` needed **3 more files** once the first wave was fixed (four more `SseEventSink.close()` sites). `src/test` had **13 files** with API breakage, plus **17 files** that needed `throws` for `close()` | trial |
| Netty 4.2 under Reactor Netty 1.2.18 and the AWS `netty-nio-client` is an unverified risk | **Both work on Netty 4.2.20**: event loop construction, a plain HTTP exchange, a TLS exchange, and rejecting an invalid certificate. AWS issue #6757 concerns callers that hand the SDK a custom `SdkEventLoopGroup`; EDDI does not. Moving to Reactor Netty 1.3.x is still right (it is the line officially built on Netty 4.2; see the existing `pom.xml` comment and `ReactorNettyNettyCompatibilityTest`) | probe, source |
| Port `NullSafeExemplarSamplerProducer` | The 4.0.1 built-in `OpenTelemetryExemplarSamplerProvider` is already null-safe (it checks `QuarkusContextStorage` for null). **Delete EDDI's producer**, then keep `StartupHygieneTest`'s assertion pointed at the built-in. Done this way, the extra work becomes a deletion | source |
| REST "most likely" ignores Jackson 2 `@JsonSerialize` | **Proven.** A `long` revision annotated with Jackson 2 `ToStringSerializer` is written as `9007199254740993` by Jackson 3 and as `"9007199254740993"` by Jackson 2 | probe |
| Jackson 3 defaults: only the six in the Quarkus guide | Jackson 3 changes **16 defaults**. Quarkus restores **two** (`fail-on-empty-beans`, `write-durations-as-timestamps`). The rest reach the REST wire unless EDDI restores them (§4.1). `JsonMapper.Builder.configureForJackson2()` restores them all at once, and the trial confirmed it restores lenient parsing | source, probe |
| "Option A then maybe B" for Jackson | Refined in §4. Quarkus's mapper producer is a **`@DefaultBean`**, so EDDI can **own the single `JsonMapper`** that Quarkus REST uses. This removes the "two configs drifting apart" problem of the dual stack | jar |
| The `quarkus update` recipe is mostly property renames | Its Jackson part is a blanket `UpgradeJackson_2_3` that **deletes explicit feature flags that now equal Jackson 3 defaults**. It never adds `configureForJackson2()` and does not rename `ObjectMapperCustomizer`. Do not apply it as generated | source |
| `jinjava` is a Jackson 2 seam in EDDI | It is not used by EDDI code; it comes in transitively via `jlama`. The Jackson 2 seams in EDDI's own code are langchain4j (whole LLM layer), swagger-parser (`McpApiToolBuilder`) and WireMock (tests only) | trial grep |
| — (missed) | **`SortPropertiesAlphabetically`, enums via `toString()`, `FIX_FIELD_NAME_UPPER_CASE_PREFIX` and nesting depth 500** all change Jackson 3's output or parsing limits. Checked against EDDI: **no enum overrides `toString()`**, and one getter (`AuthType.isOAuth()`, on an enum) hits the upper-case-prefix rule. So today's exposure is small, but nothing protects it from changing later | trial grep |
| — (missed) | **`quarkus-eddi` (the Quarkus SDK) is on Quarkus 3.17.7.** It needs its own Quarkus 4 release line, and ideally keeps a 3.x branch for users on 3.x LTS | source |
| — (missed) | The OTel trace sampler *type* is **build-time**. Only its ratio (`quarkus.otel.traces.sampler.arg`) is runtime. That shapes the right default (§5.4) | source |
| — (missed) | Vert.x 5.2.3's default redirect handler itself now strips `authorization`/`proxy-authorization` on cross-origin hops (CVE-2026-15075 fix). That overlaps with EDDI's own stripping as defence in depth; EDDI's policy remains the authoritative one | source |

---

## 2. Evidence from the trial

### 2.1 `src/main` — the complete set of changes needed to compile **[trial]**

| File | Change |
| --- | --- |
| `pom.xml` | platform 4.0.1, MCP server 2.1.0 (what the 4.0.1 `quarkus-mcp-server-bom` pins), `ban-jackson3` enforcer rule has to go |
| `engine/httpclient/bootstrap/HttpClientModule` | Several Vert.x 5 changes. `redirectHandler()` getter gone: build the client with `vertx.httpClientBuilder().with(options).with(poolOptions).withRedirectHandler(...)` wrapping a fresh `DefaultRedirectHandler` (impl class). `getHost()`/`getPort()` → `authority().host()/port()`. `setMaxPoolSize` → `PoolOptions.setHttp1MaxSize` |
| `engine/httpclient/impl/HttpClientWrapper` | `send(handler)`/`sendBuffer(b, handler)` → `.send().onComplete(handler)`. `CappedBufferSink` implements the `Future`-based `WriteStream` (`end()`); the callback overloads are gone |
| `engine/internal/MetricsScrapeRoute` | `io.micrometer.prometheusmetrics.PrometheusMeterRegistry`. Content types from `PrometheusTextFormatWriter`/`OpenMetricsTextFormatWriter` (same strings as before) |
| `engine/runtime/NullSafeExemplarSamplerProducer` | Ported to `Optional<io.prometheus.metrics.tracer.common.SpanContext>`. **In the real upgrade: delete it** (§1) |
| `datastore/serialization/SerializationCustomizer` | No longer an `ObjectMapperCustomizer` (the type is gone) |
| *new* `Jackson2MapperProducer` | Produces the Jackson 2 `ObjectMapper` for EDDI's 65 injection points. Quarkus 4 produces only `tools.jackson…JsonMapper` [jar] |
| *new* `RestJsonMapperCustomizer` | Jackson 3 REST configuration mirroring `SerializationCustomizer` |
| `configs/OpenApiTagSortFilter` | `@OpenApiFilter(stages = RunStage.BUILD)`. `value()` was removed in 4.0; `stages` **already exists in 3.40** [source] |
| `engine/internal/RestClusterAdmin` | `SseEventSink.close()` throws `IOException` (three sites) |
| `engine/userevents/SseUserEventSink` | same |

`VertxOutboundEngine` (the `OutboundHttp` Vert.x engine) compiled unchanged: it was written against the `Future` API.

Interceptor API used by the DNS-rebinding guard **[jar]**: `WebClientInternal.addInterceptor`, `HttpContext.clientRequest()/phase()/redirects()` and the `ClientPhase` values are identical in vertx-web-client 5.2.3. It remains an **internal** API (the javadoc says so).

### 2.2 `src/test` **[trial]**

- **17 files** need `throws Exception`, because `verify(sink).close()` now declares `IOException`.
- **13 files** use APIs that changed:

| Files | Cause |
| --- | --- |
| `HttpClientWrapper*Test` (5), `HttpClientModuleTest`, `CallerIdentityContextTest` | Vert.x impl `HeadersMultiMap` (use `MultiMap.caseInsensitiveMultiMap()`), redirect API, `authority()` |
| `VertxOutboundEnginePeerRefusalTest` | mocks `vertx.createHttpClient(...)`, which now returns `HttpClientAgent` |
| `CspPolicyTest` | uses Vert.x impl `HttpUtils.normalizePath` as an oracle; it is gone |
| `MetricsScrapeRouteTest`, `ToolCostTrackerTest`, `LlmTelemetryListenerTest`, `TenantQuotaServiceTest` | `io.micrometer.prometheus` → `io.micrometer.prometheusmetrics` |
| `StartupHygieneTest` | the exemplar API |

### 2.3 Probes against the 4.0.1 artifacts **[probe]**

| Probe | Result |
| --- | --- |
| Jackson 3 with Jackson 2 `@JsonSerialize(using = ToStringSerializer)` on a `long` | Annotation **ignored**: a number on the wire, which JavaScript cannot represent exactly above 2^53 |
| Jackson 3 defaults: `{"count":null}` into an `int`; trailing garbage after the JSON | **Both rejected** (`MismatchedInputException`, `StreamReadException`). With `configureForJackson2()` both are accepted, as today |
| Reactor Netty 1.2.18 on Netty 4.2.20 | event loop, HTTP exchange and TLS exchange OK; self-signed certificate rejected |
| AWS `netty-nio-client` 2.57.3 on Netty 4.2.20 (Bedrock streaming) | the same four checks pass |

---

## 3. Unit-suite result on the trial **[trial]**

The full unit suite (13 test files set aside, as §2.2 explains) ran **38,657 tests: 9 failures and 4 errors, in 8 classes**. **None of them is a Quarkus 4 regression in production code.**

| Class | Cause | Verdict |
| --- | --- | --- |
| `HttpClientModuleConnectedPeerTest`, `…RedirectHopTest`, `…CookieTest` | NPE in the trial's quick redirect-handler port: it built `DefaultRedirectHandler` from option getters that return `null` | **Trial bug.** After the fix (build it from `HttpClientOptions.DEFAULT_*_REDIRECT_BLOCKED_HEADERS`) all 20 `HttpClientModule*` tests pass on Vert.x 5, **including the DNS-rebinding connected-peer guard and the private-hop redirect refusal** |
| `OutboundHttpTracePropagationTest`, `A2ATaskCredentialWiringTest` | **OpenTelemetry SDK 1.67 returns a no-op tracer when an `SdkTracerProvider` has no span processor** [probe]. These fixtures build one without, so their span is invalid and correctly not propagated | **Test fixture.** Add `SimpleSpanProcessor` + `InMemorySpanExporter`. Side finding: valid spans now carry trace flags `03` (W3C level-2 random bit), not `01` |
| `ImportStyleTest` | The trial wrote an inline `java.io.IOException` | Trial artefact |
| `DocumentationLinksTest` | A changelog links to `CspPolicyTest`, which was set aside | Trial artefact |
| `SharedWorkingDirTmpGuardTest` | Flags `RestImportServiceOversightGuardTest`, which the trial did not touch | Unrelated to the upgrade; check it on `main` |

Not covered by this run: the 13 set-aside test files (they need porting), the ITs (`*IT.java`), the UI suites, and a live boot (Quarkus augmentation and CDI resolution of the 65 Jackson 2 injection points).

---

## 4. JSON — the decision that shapes everything else

### 4.1 Facts

- **Mapper producer.** Quarkus 4 produces one `tools.jackson.databind.json.JsonMapper`, as a **`@DefaultBean`** [jar]. Quarkus REST serializes every body with it [source].
- **Jackson 3 defaults versus Jackson 2** [source; restored all at once by `configureForJackson2()`]:
  - **Changed:** `SORT_PROPERTIES_ALPHABETICALLY`, `READ/WRITE_ENUMS_USING_TO_STRING`, `FAIL_ON_NULL_FOR_PRIMITIVES`, `FAIL_ON_TRAILING_TOKENS`, `FAIL_ON_UNKNOWN_PROPERTIES`, `ALLOW_FINAL_FIELDS_AS_MUTATORS`, `USE_GETTERS_AS_SETTERS`, `FIX_FIELD_NAME_UPPER_CASE_PREFIX`, `DETECT_PARAMETER_NAMES`.
  - **Dates and numbers:** `WRITE_DATES_AS_TIMESTAMPS`, `WRITE_DURATIONS_AS_TIMESTAMPS`, `WRITE_UTC_AS_OFFSET`, `ONE_BASED_MONTHS`, `STRIP_TRAILING_BIGDECIMAL_ZEROES`.
  - **`FAIL_ON_EMPTY_BEANS`** also changed.
  - **Also changed, and not covered by `configureForJackson2()`:** `DEFAULT_VIEW_INCLUSION`, and the maximum nesting depth (1000 → 500).
- **Annotations.** Jackson 3 reads `com.fasterxml.jackson.annotation.*`, which is shared with Jackson 2. It does **not** read `com.fasterxml.jackson.databind.annotation.*` [source, probe]. EDDI's databind annotations are on `datastore/serialization/Id` (`@JsonSerialize`/`@JsonDeserialize`) and on `engine/model/ClusterAdminModels` (`ToStringSerializer` on lease revisions and fences).
- **Jackson 3 `ObjectMapper` is immutable.** Configuration happens only through `JsonMapper.builder()`. EDDI has **116** `new ObjectMapper()` / `builder()` / format-mapper constructions in `src/main` [trial grep]. Under Jackson 3, each of them gets raw Jackson 3 defaults unless built from a shared recipe.
- **`JsonNode` semantics** [source]:
  - `asText()` now throws on objects and arrays. EDDI has 128 call sites.
  - `textValue()` now throws on non-strings (11 sites).
  - `asInt()` and friends throw when the value cannot be converted.
  - `fields()` / `fieldNames()` / `elements()` / `isTextual()` are renamed (121 sites).
  - The OpenRewrite recipe renames them; it does not judge whether the new throwing behaviour is safe at each call site.
- **Library readiness for Jackson 3** [source]:

| Ready | Not ready |
| --- | --- |
| bson4jackson 3.2.0 | langchain4j core: Jackson 2, with an opt-in `langchain4j-jackson3` module |
| json-schema-validator 3.0.9 | swagger-parser: 3.0 is unreleased (`McpApiToolBuilder`) |
| victools 5.0.0 (watch its issue #576: numeric schema keywords serialized as strings — this feeds LLM tool schemas) | WireMock: tests only |
| json-path 3.0.0 (Jackson 3 providers) | |
| REST Assured 7.0.0 (prefers Jackson 3 when both are present) | |

### 4.2 Target state

1. **EDDI owns exactly one Jackson 3 mapper recipe** in a single package (for example `datastore/serialization/EddiJson`). It has three builders:
   - `rest()`: `configureForJackson2()` plus today's `SerializationCustomizer` rules (`NON_NULL`, no `FAIL_ON_UNKNOWN_PROPERTIES`, `Instant` as an ISO string).
   - `persistence()`: the same base, with dates kept numeric (`MongoScheduleStore` range queries and `GroupConversationStore` sorting depend on it).
   - `strict()`: for the configuration write path that `StrictConfigurationBodyInterceptor` guards today.

   **As built:** the REST recipe is a `JsonMapperBuilderCustomizer` at `MINIMUM_PRIORITY` (`RestJsonMapperCustomizer`), plus a `JsonFactoryBuilderCustomizer` (`RestJsonFactoryCustomizer`).
   - Quarkus applies its own `quarkus.jackson.*` customizer first and EDDI's last, so EDDI's settings win.
   - Customizers from other extensions (module registrations) still apply.
   - Replacing Quarkus' `@DefaultBean` producer (possible: it is one [jar]) was rejected for that reason.
2. **The wire format is a contract and does not change silently.** Byte-for-byte JSON contract tests over the REST models and over stored documents (both MongoDB and PostgreSQL) are written **before** the bump, on 3.40, and must stay green through it.
3. **Strictness is a deliberate, versioned decision, not a side effect.**
   - Recommended: adopt `FAIL_ON_TRAILING_TOKENS=true` on inbound REST. Trailing garbage after a JSON body is a request-smuggling and confusion vector, and no legitimate client sends it.
   - Keep `FAIL_ON_NULL_FOR_PRIMITIVES=false` until the Manager, Workforce, Chat UI and SDKs are checked.
   - Announce both in the release notes.
4. **EDDI's own code imports only `tools.jackson.*` and `com.fasterxml.jackson.annotation.*`.** Jackson 2 remains on the classpath only transitively (langchain4j, swagger-parser, WireMock, jlama). Calls across those seams go through one bridge class per library.
5. **Guards:**
   - an import-style test that fails on `com.fasterxml.jackson.(core|databind|dataformat|datatype)` in `src/main`, outside the bridge classes;
   - a test that fails on `JsonMapper.builder()` / `new ObjectMapper` outside `EddiJson`;
   - a test that fails on any `com.fasterxml.jackson.databind.annotation` import anywhere (the silent-ignore trap).

### 4.3 How to get there — staged, never a big bang

| Step | When | What |
| --- | --- | --- |
| J0 | on 3.40 | Contract tests for REST and storage JSON (both databases). Put **both** Jackson 2 and Jackson 3 databind annotations on `Id` and `ClusterAdminModels` (each Jackson reads only its own), so the bump cannot drop them |
| J1 | the bump PR | EDDI-produced `JsonMapper` (Jackson 3, `configureForJackson2()` + recipe) for REST. EDDI-produced Jackson 2 `ObjectMapper` for EDDI's own code (65 injection points), built from the existing `configureObjectMapper`. A parity test asserts that both mappers produce identical JSON for the contract fixtures |
| J2 | after the bump, its own PR series | EDDI code moves to Jackson 3 **package by package** (each PR under 100 files): OpenRewrite `UpgradeJackson_2_3` **with the default-flag deletion step removed**, then a manual review of every `asText`/`textValue`/`asInt` call site the recipe touched. The persistence layer moves together with bson4jackson 3.2, json-schema-validator 3 and victools 5. Postgres JSONB uses the same `persistence()` recipe |
| J3 | when the recipe is complete | Delete `Jackson2MapperProducer`, the Jackson 2 pins in `pom.xml` and the Jackson 2 databind annotations. Switch on the three guards |
| J4 | when upstream ships | swagger-parser 3.x and langchain4j-jackson3 remove the last two seams |

---

## 5. Everything else — impact and target state

### 5.1 Outbound HTTP (Vert.x 5)

- **Today:** two stacks.
  - `OutboundHttp` with `VertxOutboundEngine` already uses the `Future` API and compiles unchanged.
  - The legacy `httpcalls` stack (`HttpClientModule`, 636 lines; `HttpClientWrapper`, 640 lines) needed the only real Vert.x port. Its SSRF interceptor lives on Vert.x **internal** API.
- **Target:** one stack. Finish Phase 5 of [`http-client-consolidation-plan.md`](http-client-consolidation-plan.md) **on 3.40, before the bump**. `httpcalls` then moves onto `OutboundHttp` (`APICALLS` profile, `MethodRule.VERTX_COMPAT`), and the two legacy files and their 7 tests are **deleted rather than ported**.
  - The connected-peer check then lives only in `VertxOutboundEngine`, which uses the public `HttpClient` API.
  - Keep `eddi.http.outbound.engine` defaults as they are; Vert.x 5's own cross-origin header stripping is a second layer, not a replacement.
- **Guard:** `quarkus.vertx.use-async-dns` is build-time in 4.0. The SSRF reasoning assumes it is off. Add a test asserting it is unset or false. The fallback, if Phase 5 slips, is the trial port in §2.1, about 40 lines.

### 5.2 Netty 4.2

- **Verified working** for both third-party Netty clients **[probe]**.
- **Target:** Reactor Netty **1.3.x** (built on Netty 4.2) in the bump PR, as the existing `pom.xml` comment prescribes.
- Add an AWS counterpart to `ReactorNettyNettyCompatibilityTest` (build `NettyNioAsyncHttpClient`, one exchange against a local server), because AWS does not officially support Netty 4.2 yet (issue #6757).
- Update the `reactor-netty-http` Dependabot ignore.

### 5.3 Metrics (Micrometer + Prometheus client 1.x)

- Port `MetricsScrapeRoute` (package and content-type constants).
- **Delete** `NullSafeExemplarSamplerProducer`.
- **Output changes** [source]:
  - timer and summary `_count` values lose `.0` (counters keep it; measured live);
  - `_total` is still emitted;
  - `http_server_requests_seconds_*` is unchanged, so dashboards and alerts that use it keep working;
  - a meter that asks for both histogram and percentiles now emits only the histogram;
  - LongTaskTimers with buckets become `gaugehistogram`.
- **Target:**
  - one pipeline (Micrometer → Prometheus);
  - set `quarkus.otel.metrics.enabled=false` (build-time) explicitly, because 4.0 turns OpenTelemetry metrics on by default next to Prometheus;
  - re-import the shipped Grafana dashboards against a 4.0 scrape to confirm every panel query still returns data.

### 5.4 Tracing (OpenTelemetry)

**The protocol default changes.** It goes from `grpc` on 4317 to `http/protobuf` on 4318. EDDI sets a 4317 endpoint and no protocol in:
- `application.properties`
- `docker-compose.monitoring.yml`
- the Helm `eddi.tracing.otlpEndpoint`, `otlpPort: 4317` and NetworkPolicy egress
- the monitoring guide and the configuration reference

**As built:** EDDI **keeps gRPC on 4317** and sets `quarkus.otel.exporter.otlp.protocol=grpc` explicitly.
- Moving to the new default would silently break every operator endpoint that is configured for gRPC.
- An HTTP-only collector is one environment variable away.
- Helm, compose and the NetworkPolicy port need no change.

**Sampling.** The default becomes 10%, and the sampler type is build-time.

**Target:**
- build with `quarkus.otel.traces.sampler=parentbased_traceidratio`;
- keep `quarkus.otel.traces.sampler.arg=1.0` as EDDI's default;
- this gives operators a **runtime** knob (`QUARKUS_OTEL_TRACES_SAMPLER_ARG`), which `parentbased_always_on` would not;
- **Follow-up:** the Helm chart has no generic extra-environment value, so exposing the ratio there needs a chart value (`eddi.tracing.sampleRatio` → `QUARKUS_OTEL_TRACES_SAMPLER_ARG`) and a chart version bump. Compose and plain Docker users can set the variable today. Also off: `quarkus.otel.logs.enabled` (OTLP logs would ship every log line to the collector) and `quarkus.otel.metrics.enabled`.

**Semantic conventions.** `deployment.environment` → `deployment.environment.name`, `enduser.role` → `user.roles`, `db.user` and `db.connection_string` removed. Check the shipped Tempo/Grafana queries.

**Behaviour change.** `quarkus.otel.traces.enabled=false` now also stops propagation. EDDI uses `sdk.disabled` instead, so it is unaffected. Document `traces.exporter=none` for operators who want propagation without export.

### 5.5 CDI 5

- `@io.quarkus.arc.DefaultBean` is deprecated for removal. **Target:** `@jakarta.enterprise.inject.Reserve` plus `@Priority(0)` in 95 files, as a mechanical PR right after the bump (the update recipe does it).
- `@Startup` is not deprecated; `@Eager` is optional.

### 5.6 Jakarta REST 4

- `SseEventSink.close()` now throws `IOException`. **Target:** one `SseSinks.closeQuietly(sink)` helper replacing the five hand-written close blocks. Tests verify the helper, not `close()`.
- `@Consumes`/`@Produces` are now enforced on sub-resources (415/406). Confirm with the Backend E2E and Manager E2E suites, not by reading code.
- Endpoints may no longer return a REST-Client `Response`. EDDI does not do this [trial grep].
- `@OpenApiFilter(stages = …)` already works on 3.40, so switch now.

### 5.7 MCP server

- The 4.0.1 platform pins **2.1.0**.
- **Target:** import `io.quarkus.platform:quarkus-mcp-server-bom:${quarkus.platform.version}` and drop the hand-kept `quarkus-mcp-server.version` property, so the MCP server always matches the platform.
- Verify with `SkillToolReferencesTest`, the MCP ITs, and a live `tools/list` diff between 3.40 and 4.0.

### 5.8 Security and OIDC

- **Nothing breaking for EDDI's properties-only OIDC** [source]: `role-claim-path` is unchanged; `HttpAuthenticationMechanism` is unchanged apart from its Vert.x 5 `RoutingContext`.
- No removed `quarkus.oidc.tls.*` / `proxy.*` keys are set anywhere (properties, Helm, compose, `.env.example`, docs) [trial grep].
- **Watch 4.1:** HMAC-signed JWTs will need `require-jwt-introspection-only`. EDDI uses Keycloak RS256, so it should be unaffected — check `OpenAiPermitModeAuthMechanism` and endpoint tokens.
- **Verify** with the `Auth E2E (Keycloak)` job.

### 5.9 Platform, tooling and repository hygiene

- **Container:** already UBI 10 and Java 25. Unchanged.
- **Enforcer:** replace `ban-jackson3` with the import guards in §4.2. Drop the Dependabot major-version ignores for bson4jackson and json-schema-validator once J2 lands.
- **Tests on Vert.x internals:** replace with public APIs (`MultiMap.caseInsensitiveMultiMap()`; a project-owned path normalizer for `CspPolicyTest`). Do this on 3.40 too, where those public APIs already exist.
- **Docs to update:**
  - `AGENTS.md` (Vert.x versions in the HTTP section)
  - `docs/architecture.md`
  - `docs/monitoring/*`
  - `docs/configuration-reference.md`
  - `planning/http-client-consolidation-plan.md` (its Vert.x 4.5 baseline)
  - a changelog fragment, with an Upgrade notes section in the release notes (OTLP!)
- **Helm:** the chart version bump (and `EXPECTED_CHART_VERSION`) for the OTLP port and protocol change.
- **Platform Operator (§4.6 rule 6):** OTLP port and protocol, and the sampler knob, are things an admin will ask about. Update the system prompt and bump `operator-revision.json`.
- **`quarkus-eddi` SDK:** a Quarkus 4 release line in its own repository (Java 21 baseline stays), plus a 3.x branch.

### 5.10 Not applicable to EDDI (checked)

Hibernate ORM / Reactive / Search, gRPC, Kubernetes client, Spring compatibility, Avro, Redis, Flyway, Infinispan, the mailer properties, WebSockets Next, and Elytron.

EDDI uses JDBC through Agroal, so the raised PostgreSQL minimum (16) does not apply. Still, the Testcontainers and Compose Postgres images should stay on a supported version.

---

## 6. Roadmap

Each PR stays under 100 files and keeps CI files apart (repository convention). PRs marked **3.40** can merge to `main` now and keep their value whatever the timing of the bump.

| # | PR | Runs on | Size | Depends on |
| --- | --- | --- | --- | --- |
| P1 | `httpcalls` onto `OutboundHttp`; delete `HttpClientModule`/`HttpClientWrapper` (consolidation Phase 5) | 3.40 | L | — |
| P2 | JSON contract tests (REST + MongoDB + PostgreSQL); dual Jackson 2+3 databind annotations on `Id` / `ClusterAdminModels` | 3.40 | M | — |
| P3 | Telemetry made explicit: OTLP protocol+endpoint, `parentbased_traceidratio` + runtime ratio, Helm `sampleRatio`, NetworkPolicy port, docs, Operator prompt + revision | 3.40 | M | — |
| P4 | Remove Vert.x-internal and simpleclient-internal usage from tests; `SseSinks.closeQuietly`; `@OpenApiFilter(stages=…)`; AWS Netty compatibility test | 3.40 | M | — |
| **P5** | **The bump**: platform 4.0.x (or the first 4.x LTS), MCP via platform BOM, Reactor Netty 1.3.x, Prometheus 1.x port, delete exemplar producer, `JsonMapper` + Jackson 2 producers (J1), `otel.metrics.enabled=false`, drop `ban-jackson3`, `use-async-dns` guard, changelog + release notes | 4.x | S–M | P1–P4 |
| P6 | `@DefaultBean` → `@Reserve` (95 files, recipe) | 4.x | M (mechanical) | P5 |
| P7…P10 | Jackson 3 for EDDI code, package by package (J2), then J3 cleanup and guards | 4.x | L total | P5 |
| P11 | Opportunities (§7), each on its own evidence | 4.x | — | P5 |
| SDK | `quarkus-eddi` Quarkus 4 line | other repo | M | — |

**Verification for P5** (beyond CI):
- the full unit suite plus the ITs on **both MongoDB and PostgreSQL**;
- a live instance on each database:
  - `/openapi` diffed against 3.40;
  - the JSON of a representative set of endpoints diffed against 3.40 (agents, conversations with HITL, cluster admin, `/v1` OpenAI-compatible streaming);
  - an MCP `tools/list` diff;
  - Prometheus scrape diff;
  - trace export to a real collector over `http/protobuf`;
- Keycloak auth E2E;
- the Azure OpenAI and Bedrock streaming paths against real endpoints.

**Timing:**
- 3.40 is supported until the end of September 2027; a 4.x LTS is only tentatively planned around March 2027.
- P1–P4 are worth doing now regardless.
- Land P5 on the first 4.x LTS, or earlier if a needed feature or a CVE forces it. By then most Quarkiverse and platform members will have caught up.

---

## 7. Opportunities — ranked by value to EDDI

| Opportunity | Why it matters here | How to adopt |
| --- | --- | --- |
| **One EDDI-owned JSON mapper (§4)** | Ends a long-standing class of "which mapper is this?" bugs; the comments in `SerializationCustomizer` and `StrictConfigurationBodyInterceptor` exist because of it | P5 + J-series |
| **Virtual threads for blocking REST** (`quarkus.rest.blocking.signatures.execution.mode=virtual-thread`, build-time) | Pipeline turns block on LLM I/O for seconds; worker-pool exhaustion is a known throughput limit (`throughput-optimization-plan.md`) | Load-test first: pinning through `synchronized` in drivers and libraries, and the MongoDB driver's behaviour under VTs. Adopt only on numbers |
| **Post-quantum TLS** (`quarkus.tls.key-exchange-groups`, `pqc-enforcement-policy`) | Fits security-as-architecture and the compliance story; configuration only | A documented opt-in profile; no default change until clients are known to negotiate it |
| **Observation API** (`@Observed`) | One annotation instead of the hand-paired spans and timers in `LifecycleManager`, `ToolExecutionService` and `LlmTelemetryListener` | Pilot on one task type; keep metric names stable |
| **Vert.x 5 native redirect hardening** | Cross-origin credential stripping in the default handler adds defence in depth under `OutboundHttp` | Free with P1 + P5 |
| **Dev UI observability dashboard** | Traces and metrics in dev mode with no setup | Free |
| **Quarkus Agent MCP** | Version-matched Quarkus docs and dev-mode control for AI coding sessions on this repo | Developer tooling only |
| Native transports (epoll / io_uring) in native mode | Only relevant once `native-image-migration.md` resumes | Later |
| Quarkus Data, HTTP/3, gRPC | No current use in EDDI | Skip |

---

## 8. Risks and open questions

1. **Wire-format drift.** This is the top risk. Mitigated by P2 before P5, and by EDDI owning the REST mapper.
2. **`asText()` throwing on containers** during J2 (128 sites). Each call site needs a review; the recipe cannot judge them.
3. **victools 5 issue #576.** Numeric schema keywords would be serialized as strings in LLM tool schemas. Pin 4.38 until it is fixed, or test tool-schema output byte for byte.
4. **The `httpcalls` SSRF guard on internal Vert.x API.** P1 removes it; if P1 slips, the trial port plus `HttpClientModuleConnectedPeerTest` must run green against Vert.x 5 before P5 merges.
5. **Quarkiverse and SDK lag.** Check that every Quarkiverse extension EDDI uses has a 4.x release at P5 time. Today that is only `quarkus-mcp-server`, which is ready.
6. **4.1 changes** (OIDC HMAC tokens, tenant id validation). Read `Migration-Guide-4.1` before landing on 4.1+.

---

## 9. Trial artefacts

- `planning/quarkus-4-trial.patch`: the trial diff (main ports, the two producers, the test `throws` edits). Throwaway quality: the `RestJsonMapperCustomizer` there does **not** call `configureForJackson2()`, and the HTTP port is untested.
- Set aside during the run: the 13 test files listed in §2.2.

## 10. Commands used

- Trial build: platform 4.0.1, `-Denforcer.skip=true -DskipUi=true`.
- Unit suite: `JAVA_TOOL_OPTIONS=-Djdk.net.unixdomain.tmpdir=C:/tmp/u`, to avoid the Windows "Unable to establish loopback connection" baseline noise.
- Probes: plain `java Probe.java` against the 4.0.1 runtime classpath (`dependency:build-classpath`).

## 11. Sources

- Quarkus 4.0 release post: https://quarkus.io/blog/quarkus-4-0-released/
- Migration Guide 4.0 (live wiki, read 2026-12-01): https://github.com/quarkusio/quarkus/wiki/Migration-Guide-4.0
- Road to Quarkus 4: https://github.com/quarkusio/quarkus/discussions/52020
- Jackson 3 migration guide: https://github.com/FasterXML/jackson/blob/main/jackson3/MIGRATING_TO_JACKSON_3.md
- JSTEP-2 (default changes): https://github.com/FasterXML/jackson-future-ideas/wiki/JSTEP-2
- OpenRewrite Jackson 2→3 recipe: https://github.com/openrewrite/rewrite-jackson/blob/main/src/main/resources/META-INF/rewrite/jackson-2-3.yml
- Quarkus update recipe: https://github.com/quarkusio/quarkus-updates/blob/main/recipes/src/main/resources/quarkus-updates/core/4.0.alpha1.yaml
- Vert.x 5 migration guide: https://vertx.io/docs/guides/vertx-5-migration-guide/
- Netty 4.2 migration guide: https://netty.io/wiki/netty-4.2-migration-guide.html
- Reactor Netty 1.3.0: https://github.com/reactor/reactor-netty/releases/tag/v1.3.0
- AWS SDK Netty 4.2 support: https://github.com/aws/aws-sdk-java-v2/issues/6757
- Micrometer 1.13 migration (Prometheus client 1.x): https://github.com/micrometer-metrics/micrometer/wiki/1.13-Migration-Guide
- Quarkus 4.0.1 exemplar provider: https://github.com/quarkusio/quarkus/tree/4.0.1/extensions/micrometer/runtime/src/main/java/io/quarkus/micrometer/runtime/export/exemplars
- langchain4j and Jackson 3: https://github.com/langchain4j/langchain4j/blob/main/docs/docs/tutorials/jackson-3.md
- swagger-parser Jackson 3: https://github.com/swagger-api/swagger-parser/issues/2261
- victools changelog: https://github.com/victools/jsonschema-generator/blob/main/CHANGELOG.md
