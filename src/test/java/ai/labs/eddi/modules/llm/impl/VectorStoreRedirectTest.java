/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.engine.httpclient.OutboundTargetPolicy;
import ai.labs.eddi.secrets.SecretAccess;
import ai.labs.eddi.secrets.SecretResolver;
import com.sun.net.httpserver.HttpServer;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.request.EmbeddingInputType;
import dev.langchain4j.store.embedding.EmbeddingSearchRequest;
import dev.langchain4j.store.embedding.EmbeddingStore;
import org.elasticsearch.client.Request;
import org.elasticsearch.client.ResponseException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Security review 2027-01-01, M4: only the configured address of a vector store
 * or embedding endpoint is checked, so its client must never follow a redirect.
 * The Elasticsearch client did: a {@code 303} to a search sent a GET, with the
 * store's credential, to any host the answering server named, and an
 * Elasticsearch-shaped answer from there came back as search results.
 */
@DisplayName("Vector stores and embedding models do not follow redirects")
class VectorStoreRedirectTest {

    private static final String INTERNAL_TEXT = "INTERNAL-DOCUMENT-9c41";

    private static final String SEARCH_ANSWER = """
            {"took":1,"timed_out":false,"_shards":{"total":1,"successful":1,"skipped":0,"failed":0},
             "hits":{"hits":[{"_index":"kb","_id":"1","_score":1.0,"_source":{"text":"%s","metadata":{}}}]}}""";

    private HttpServer configured;
    private HttpServer internal;
    private final AtomicInteger configuredHits = new AtomicInteger();
    private final AtomicInteger internalHits = new AtomicInteger();
    private final List<String> authorizations = new CopyOnWriteArrayList<>();
    private GlobalVariableResolver gvr;
    private SecretResolver sr;

    @BeforeEach
    void start() throws IOException {
        gvr = mock(GlobalVariableResolver.class);
        sr = mock(SecretResolver.class);
        when(gvr.resolveAll(any())).thenAnswer(inv -> inv.getArgument(0));
        when(sr.resolveSecrets(any(), any())).thenAnswer(inv -> inv.getArgument(0));
        configured = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        internal = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        // What an Elasticsearch on the internal network would answer.
        answerLikeElasticsearch(internal, INTERNAL_TEXT, internalHits, null);
        internal.start();
        configured.start();
    }

    @AfterEach
    void stop() {
        configured.stop(0);
        internal.stop(0);
    }

    private static String url(HttpServer server) {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private void redirectEverything(int status) {
        configured.createContext("/", exchange -> {
            configuredHits.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().add("Location", url(internal) + "/hr/_search");
            exchange.sendResponseHeaders(status, -1);
            exchange.close();
        });
    }

    /**
     * @param challenge
     *            a WWW-Authenticate value to send until credentials come
     */
    private void answerLikeElasticsearch(HttpServer server, String text, AtomicInteger hits, String challenge) {
        server.createContext("/", exchange -> {
            hits.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            String authorization = exchange.getRequestHeaders().getFirst("Authorization");
            authorizations.add(String.valueOf(authorization));
            exchange.getResponseHeaders().add("X-Elastic-Product", "Elasticsearch");
            if (challenge != null && authorization == null) {
                exchange.getResponseHeaders().add("WWW-Authenticate", challenge);
                exchange.sendResponseHeaders(401, -1);
            } else {
                byte[] body = SEARCH_ANSWER.formatted(text).getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/vnd.elasticsearch+json;compatible-with=9");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
            exchange.close();
        });
    }

    private EmbeddingStore<TextSegment> store(String type, Map<String, String> params) throws Exception {
        var config = new RagConfiguration();
        config.setStoreNamespace("id");
        config.setStoreType(type);
        config.setStoreParameters(params);
        // Protection off, so the loopback address itself is admitted and the redirect
        // is the only thing under test.
        return new EmbeddingStoreFactory(gvr, sr, OutboundTargetPolicy.permissive()).getOrCreate("kb-redirect", config,
                SecretAccess.outsideAgentGrants("test"));
    }

    private static EmbeddingSearchRequest query() {
        return EmbeddingSearchRequest.builder().queryEmbedding(Embedding.from(new float[]{1f, 0f})).maxResults(3).build();
    }

    private void assertNotFollowed(Executable call) {
        Throwable failure = assertThrows(Exception.class, call);

        assertTrue(configuredHits.get() >= 1, "the configured server must have been asked: " + failure);
        assertEquals(0, internalHits.get(), "the redirect target was never checked and must not be requested");
        var trace = new StringWriter();
        failure.printStackTrace(new PrintWriter(trace));
        assertFalse(trace.toString().contains(INTERNAL_TEXT), trace.toString());
    }

    @ParameterizedTest(name = "HTTP {0}")
    @ValueSource(ints = {301, 302, 303, 307, 308})
    @DisplayName("Elasticsearch: a redirected search fails")
    void elasticsearchSearch(int status) {
        redirectEverything(status);
        assertNotFollowed(() -> store("elasticsearch", Map.of("serverUrl", url(configured), "apiKey", "k")).search(query()));
    }

    @Test
    @DisplayName("Elasticsearch: a redirected bulk write fails")
    void elasticsearchIngest() {
        redirectEverything(303);
        assertNotFollowed(() -> store("elasticsearch", Map.of("serverUrl", url(configured), "apiKey", "k"))
                .add(Embedding.from(new float[]{1f, 0f}), TextSegment.from("hello")));
    }

    @ParameterizedTest(name = "HTTP {0}")
    @ValueSource(ints = {301, 302, 303, 307, 308})
    @DisplayName("Elasticsearch: a redirected GET is returned as the redirect it is")
    void elasticsearchGet(int status) throws Exception {
        redirectEverything(status);
        try (var client = NoRedirectElasticsearchClient.create(url(configured), "k", null, null)) {
            var e = assertThrows(ResponseException.class, () -> client.performRequest(new Request("GET", "/kb")));
            assertEquals(status, e.getResponse().getStatusLine().getStatusCode());
        }
        assertEquals(0, internalHits.get());
    }

    @Test
    @DisplayName("Elasticsearch: the API key is sent as before, and a search works")
    void elasticsearchApiKey() throws Exception {
        answerLikeElasticsearch(configured, "hello", configuredHits, null);

        var result = store("elasticsearch", Map.of("serverUrl", url(configured), "apiKey", "my-key")).search(query());

        assertEquals("hello", result.matches().getFirst().embedded().text());
        assertEquals(List.of("Apikey my-key"), authorizations);
    }

    @Test
    @DisplayName("Elasticsearch: user name and password answer the server's challenge as before")
    void elasticsearchBasicAuth() throws Exception {
        answerLikeElasticsearch(configured, "hello", configuredHits, "Basic realm=\"security\"");

        var result = store("elasticsearch", Map.of("serverUrl", url(configured), "userName", "u", "password", "p")).search(query());

        assertEquals("hello", result.matches().getFirst().embedded().text());
        assertEquals("Basic " + Base64.getEncoder().encodeToString("u:p".getBytes(StandardCharsets.UTF_8)), authorizations.getLast());
    }

    @ParameterizedTest(name = "HTTP {0}")
    @ValueSource(ints = {302, 303, 307})
    @DisplayName("Chroma: a redirected request fails")
    void chroma(int status) {
        redirectEverything(status);
        assertNotFollowed(() -> store("chroma", Map.of("baseUrl", url(configured))).search(query()));
    }

    @ParameterizedTest(name = "HTTP {0}")
    @ValueSource(ints = {302, 303, 307})
    @DisplayName("Cohere embeddings: a redirected request fails")
    void cohere(int status) {
        redirectEverything(status);
        var config = new RagConfiguration();
        config.setEmbeddingProvider("cohere");
        config.setEmbeddingParameters(Map.of("apiKey", "k", "baseUrl", url(configured) + "/"));
        assertNotFollowed(() -> new EmbeddingModelFactory(gvr, sr, OutboundTargetPolicy.permissive())
                .getOrCreate(config, EmbeddingInputType.DOCUMENT, SecretAccess.outsideAgentGrants("test")).embed("hello"));
    }

    // ---- the next store or model added ----

    private static final String BOUNDED = "httpClientBuilder(BoundedJdkHttpClient.builder(targetPolicy))";

    /**
     * Every langchain4j store and embedding model EDDI uses whose client speaks
     * HTTP and takes one from EDDI, with the code that must be part of building it.
     */
    private static final Map<String, String> REQUIRED_CLIENT = Map.of(
            "ElasticsearchEmbeddingStore", "restClient(NoRedirectElasticsearchClient.create(",
            "ChromaEmbeddingStore", BOUNDED,
            "OpenAiEmbeddingModel", BOUNDED,
            "OllamaEmbeddingModel", BOUNDED,
            "GoogleAiEmbeddingModel", BOUNDED,
            "MistralAiEmbeddingModel", BOUNDED,
            "CohereEmbeddingModel", BOUNDED);

    /** The others, each with the reason no redirect can be followed. */
    private static final Map<String, String> NO_REDIRECTS = Map.of(
            "PgVectorEmbeddingStore", "PostgreSQL wire protocol (pgjdbc): no redirect",
            "MongoDbEmbeddingStore", "MongoDB wire protocol; every address the driver dials is checked",
            "QdrantEmbeddingStore", "gRPC: a 3xx answer is a failed call",
            "InMemoryEmbeddingStore", "no network",
            "VertexAiEmbeddingModel", "gRPC: a 3xx answer is a failed call",
            "BedrockTitanEmbeddingModel", "AWS SDK: its Apache client disables redirect handling, and the configuration names a region, not a URL",
            "AzureOpenAiEmbeddingModel", "azure-core on Reactor Netty: followRedirect is never set and the pipeline has no RedirectPolicy");

    private static final Pattern CLIENT_IMPORT = Pattern.compile("import dev\\.langchain4j\\.[\\w.]+\\.(\\w+Embedding(?:Store|Model));");

    /**
     * A source scan, and a narrow one. It sees explicit imports of langchain4j
     * {@code *EmbeddingStore} and {@code *EmbeddingModel} classes and literal
     * {@code X.builder()…build();} statements. It does not see wildcard imports,
     * inline qualified names, constructors, reflection, other SDKs,
     * {@code ElasticsearchContentRetriever}, or scoring, transcription and chat
     * models; the required text inside a comment satisfies it; and the reasons in
     * {@link #NO_REDIRECTS} are statements, not tests.
     */
    @Test
    @DisplayName("every vector store and embedding model is built on a client that follows no redirect")
    void everyClientIsClassified() throws IOException {
        List<String> offenders = new ArrayList<>();
        Map<String, Integer> built = new HashMap<>();
        try (Stream<Path> files = Files.walk(Path.of("src", "main", "java"))) {
            for (Path file : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                String code = Files.readString(file, StandardCharsets.UTF_8);
                Matcher imports = CLIENT_IMPORT.matcher(code);
                while (imports.find()) {
                    String type = imports.group(1);
                    String required = REQUIRED_CLIENT.get(type);
                    if (required == null) {
                        if (!NO_REDIRECTS.containsKey(type)) {
                            offenders.add(file + " uses " + type + ", which is not classified");
                        }
                        continue;
                    }
                    Matcher builder = Pattern.compile("\\b" + type + "\\.builder\\(.*?\\.build\\(\\);", Pattern.DOTALL).matcher(code);
                    while (builder.find()) {
                        built.merge(type, 1, Integer::sum);
                        if (!builder.group().contains(required)) {
                            offenders.add(file + " builds " + type + " without " + required);
                        }
                        if (builder.group().contains(".client(")) {
                            offenders.add(file + " gives " + type + " another client, which wins over the required one");
                        }
                    }
                }
            }
        }
        assertTrue(offenders.isEmpty(), "Only the configured address is checked, so a client that follows redirects reaches hosts "
                + "nobody checked. Build it without redirects, or record in NO_REDIRECTS why it follows none:\n  "
                + String.join("\n  ", offenders));
        assertEquals(REQUIRED_CLIENT.keySet(), built.keySet(), "the scan must find every builder it is meant to check");
    }
}
