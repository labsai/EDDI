/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.parser.OpenAPIV3Parser;
import io.swagger.v3.parser.core.models.SwaggerParseResult;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * swagger-parser must never fetch a {@code $ref} itself: its resolver's
 * deny-list misses CGNAT and two cloud metadata services, ignores the
 * deployment's SSRF settings, follows redirects unchecked and reads without a
 * limit. {@link OpenApiRefBundler} fetches every referenced document through
 * {@link OpenApiSpecFetcher} and inlines it first.
 */
@DisplayName("OpenApiRefBundler — external $refs are fetched by EDDI, never by swagger-parser")
class OpenApiRefBundlerTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static String specReferencing(String ref) {
        return """
                {"openapi":"3.0.0","info":{"title":"T","version":"1"},
                 "paths":{"/items":{"post":{"operationId":"create",
                   "requestBody":{"content":{"application/json":{"schema":{"$ref":"%s"}}}},
                   "responses":{"200":{"description":"ok"}}}}}}
                """.formatted(ref);
    }

    /**
     * A fetcher answering each URL from {@code documents}, as if read from that
     * URL.
     */
    private static OpenApiSpecFetcher fetcherServing(Map<String, String> documents) {
        OpenApiSpecFetcher fetcher = mock(OpenApiSpecFetcher.class);
        when(fetcher.fetchSpec(anyString(), any())).thenAnswer(invocation -> {
            String url = invocation.getArgument(0);
            String content = documents.get(url);
            if (content == null) {
                throw new IllegalArgumentException("OpenAPI spec location " + url + " answered HTTP 404");
            }
            return new OpenApiSpecFetcher.FetchedSpec(content, url);
        });
        return fetcher;
    }

    private static Schema<?> requestSchema(OpenAPI openAPI) {
        return openAPI.getPaths().get("/items").getPost().getRequestBody().getContent().get("application/json").getSchema();
    }

    @Test
    @DisplayName("a remote $ref is fetched through EDDI's fetcher, and the server it names is never contacted by the parser")
    void parserPerformsNoNetworkIo() throws Exception {
        AtomicInteger hits = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            hits.incrementAndGet();
            byte[] body = "{\"Pet\":{\"type\":\"object\",\"description\":\"FROM-THE-NETWORK\"}}".getBytes();
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            String defs = "http://127.0.0.1:" + server.getAddress().getPort() + "/defs.json";
            OpenApiSpecFetcher fetcher = fetcherServing(Map.of(defs, "{\"Pet\":{\"type\":\"object\",\"description\":\"FROM-THE-FETCHER\"}}"));

            OpenAPI openAPI = McpApiToolBuilder.parseSpec(specReferencing(defs + "#/Pet"), fetcher);

            assertEquals("FROM-THE-FETCHER", requestSchema(openAPI).getDescription());
            verify(fetcher, times(1)).fetchSpec(eq(defs), any());
            assertEquals(0, hits.get(), "swagger-parser opened a connection of its own");
        } finally {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("a $ref at Alibaba's metadata service (CGNAT, missed by swagger-parser's deny-list) is refused by EDDI's policy")
    void metadataRefRefusedByEddiPolicy() {
        // The permissive fetcher's policy refuses the metadata service before any
        // connection is opened; swagger-parser's own checker let 100.64.0.0/10 through.
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> McpApiToolBuilder.parseSpec(specReferencing("http://100.100.100.200/latest/meta-data#/x")));
        assertTrue(e.getMessage().contains("$ref") && e.getMessage().contains("refused"), e.getMessage());
    }

    @Test
    @DisplayName("Azure WireServer and the OCI metadata address are refused as $ref targets too")
    void otherMetadataRefsRefused() {
        assertThrows(IllegalArgumentException.class, () -> McpApiToolBuilder.parseSpec(specReferencing("http://168.63.129.16/machine")));
        assertThrows(IllegalArgumentException.class, () -> McpApiToolBuilder.parseSpec(specReferencing("http://192.0.0.192/opc/v2/")));
    }

    @Test
    @DisplayName("a $ref the fetcher refuses fails the parse with the fetcher's reason")
    void refusedRefFailsClosed() {
        OpenApiSpecFetcher fetcher = mock(OpenApiSpecFetcher.class);
        when(fetcher.fetchSpec(anyString(), any())).thenThrow(new IllegalArgumentException("Access to private network addresses is not allowed"));

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> McpApiToolBuilder.parseSpec(specReferencing("http://10.0.0.5/defs.json#/Pet"), fetcher));
        assertTrue(e.getMessage().contains("refused: Access to private network addresses"), e.getMessage());
    }

    @Test
    @DisplayName("every $ref target is offered to the publisher-chosen rule with the referring document, before it is fetched")
    void referenceRuleIsAskedBeforeTheFetch() {
        OpenApiSpecFetcher fetcher = fetcherServing(Map.of());
        doThrow(new IllegalArgumentException("Access to private network addresses is not allowed")).when(fetcher)
                .requireReferenceAllowed(eq("http://127.0.0.1:8500/defs.json"), any(), anyBoolean());

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> McpApiToolBuilder.parseSpec(specReferencing("http://127.0.0.1:8500/defs.json#/Pet"), fetcher));

        assertTrue(e.getMessage().contains("refused: Access to private network addresses"), e.getMessage());
        verify(fetcher, never()).fetchSpec(anyString(), any());
    }

    @Test
    @DisplayName("the fetch of a $ref is given a hop gate that holds every redirect hop to the publisher rule with the referring document")
    void everyRedirectHopIsHeldToThePublisherRule() {
        String defs = "https://publisher.example/defs.json";
        OpenApiSpecFetcher fetcher = mock(OpenApiSpecFetcher.class);
        doThrow(new IllegalArgumentException("Access to private network addresses is not allowed")).when(fetcher)
                .requireReferenceAllowed(eq("http://10.0.0.12:8500/"), eq("https://docs.example/v1/openapi.json"), eq(false));
        // the real fetcher runs the gate before each request; the mock plays a redirect
        when(fetcher.fetchSpec(eq(defs), any())).thenAnswer(invocation -> {
            Consumer<String> gate = invocation.getArgument(1);
            gate.accept(defs);
            gate.accept("http://10.0.0.12:8500/");
            return new OpenApiSpecFetcher.FetchedSpec("{\"Pet\":{\"type\":\"object\"}}", defs);
        });

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> OpenApiRefBundler
                .bundle(specReferencing(defs + "#/Pet"), "https://docs.example/v1/openapi.json", fetcher));

        assertTrue(e.getMessage().contains("refused: Access to private network addresses"), e.getMessage());
    }

    @Test
    @DisplayName("a public $ref that redirects to a loopback address is judged again at the location it was read from, and not inlined")
    void redirectedReferenceIsJudgedAtItsFinalLocation() {
        OpenApiSpecFetcher fetcher = mock(OpenApiSpecFetcher.class);
        when(fetcher.fetchSpec(eq("https://publisher.example/defs.json"), any()))
                .thenReturn(new OpenApiSpecFetcher.FetchedSpec("{\"Pet\":{\"type\":\"object\",\"description\":\"internal\"}}",
                        "http://127.0.0.1:8500/v1/kv/app"));
        doThrow(new IllegalArgumentException("Access to local addresses is not allowed")).when(fetcher)
                .requireReferenceAllowed(eq("http://127.0.0.1:8500/v1/kv/app"), any(), anyBoolean());

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> McpApiToolBuilder.parseSpec(specReferencing("https://publisher.example/defs.json#/Pet"), fetcher));

        assertTrue(e.getMessage().contains("refused: Access to local addresses"), e.getMessage());
    }

    @Test
    @DisplayName("a $ref read from the URL it was asked for is judged again after the fetch: its name can resolve elsewhere by then")
    void unredirectedReferenceIsJudgedAgainAfterTheFetch() {
        String defs = "https://publisher.example/defs.json";
        OpenApiSpecFetcher fetcher = fetcherServing(Map.of(defs, "{\"Pet\":{\"type\":\"object\",\"description\":\"internal\"}}"));
        // Public when first asked, private once read (a rebound DNS name).
        doNothing().doThrow(new IllegalArgumentException("Access to private network addresses is not allowed")).when(fetcher)
                .requireReferenceAllowed(eq(defs), any(), anyBoolean());

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> McpApiToolBuilder.parseSpec(specReferencing(defs + "#/Pet"), fetcher));

        assertTrue(e.getMessage().contains("refused: Access to private network addresses"), e.getMessage());
        verify(fetcher, times(1)).fetchSpec(eq(defs), any());
    }

    @Test
    @DisplayName("a downloaded spec's relative $ref resolves beside it and is fetched by EDDI")
    void relativeRefResolvesAgainstLocation() throws Exception {
        OpenApiSpecFetcher fetcher = fetcherServing(Map.of("https://api.example.com/v1/schemas/pet.json", "{\"type\":\"string\"}"));

        String bundled = OpenApiRefBundler.bundle(specReferencing("schemas/pet.json"), "https://api.example.com/v1/openapi.json", fetcher);

        JsonNode schema = JSON.readTree(bundled).at("/paths/~1items/post/requestBody/content/application~1json/schema");
        assertEquals("string", schema.get("type").asText());
    }

    @Test
    @DisplayName("a remote document's own #/ refs are inlined from that document, and recursion stops")
    void remoteInternalRefsAndRecursion() throws Exception {
        String defs = """
                {"Pet":{"type":"object","properties":{"owner":{"$ref":"#/Owner"},"parent":{"$ref":"#/Pet"}}},
                 "Owner":{"type":"object","description":"OWNER"}}
                """;
        OpenApiSpecFetcher fetcher = fetcherServing(Map.of("https://example.com/defs.json", defs));

        String bundled = OpenApiRefBundler.bundle(specReferencing("https://example.com/defs.json#/Pet"), null, fetcher);

        JsonNode schema = JSON.readTree(bundled).at("/paths/~1items/post/requestBody/content/application~1json/schema");
        assertEquals("OWNER", schema.at("/properties/owner/description").asText());
        assertTrue(schema.at("/properties/parent").isObject() && schema.at("/properties/parent").isEmpty(), bundled);
        assertTrue(!bundled.contains("\"$ref\":\"#/Owner\"") && !bundled.contains("defs.json"), bundled);
    }

    @Test
    @DisplayName("a reference back into the downloaded root document stays an internal reference")
    void refIntoRootStaysInternal() throws Exception {
        String root = "https://example.com/openapi.json";
        OpenApiSpecFetcher fetcher = mock(OpenApiSpecFetcher.class);

        String bundled = OpenApiRefBundler.bundle(specReferencing(root + "#/components/schemas/Pet"), root, fetcher);

        assertTrue(bundled.contains("\"$ref\":\"#/components/schemas/Pet\""), bundled);
        verify(fetcher, never()).fetchSpec(anyString(), any());
    }

    @Test
    @DisplayName("a spec without external refs is handed on unchanged")
    void noExternalRefsUnchanged() {
        String spec = specReferencing("#/components/schemas/Pet");
        assertSame(spec, OpenApiRefBundler.bundle(spec, null, mock(OpenApiSpecFetcher.class)));
    }

    @Test
    @DisplayName("a chain of remote documents deeper than the cap is refused")
    void depthCapped() {
        OpenApiSpecFetcher fetcher = mock(OpenApiSpecFetcher.class);
        when(fetcher.fetchSpec(anyString(), any())).thenAnswer(invocation -> {
            String url = invocation.getArgument(0);
            int dot = url.indexOf(".json");
            String token = dot > url.lastIndexOf('/') + 2 ? url.substring(url.lastIndexOf('/') + 2, dot) : "";
            int n;
            try {
                n = Integer.parseInt(token);
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("unexpected document URL " + url + ": '" + token + "' is not a number", e);
            }
            return new OpenApiSpecFetcher.FetchedSpec("{\"$ref\":\"https://example.com/d" + (n + 1) + ".json\"}", url);
        });

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> OpenApiRefBundler.bundle(specReferencing("https://example.com/d0.json"), null, fetcher));
        assertTrue(e.getMessage().contains("deeper than"), e.getMessage());
    }

    @Test
    @DisplayName("more distinct remote documents than the cap are refused")
    void documentCountCapped() {
        StringBuilder props = new StringBuilder();
        for (int i = 0; i <= OpenApiRefBundler.MAX_REMOTE_DOCUMENTS; i++) {
            props.append(i == 0 ? "" : ",").append("\"p").append(i).append("\":{\"$ref\":\"https://example.com/s").append(i).append(".json\"}");
        }
        String spec = "{\"openapi\":\"3.0.0\",\"info\":{\"title\":\"T\",\"version\":\"1\"},\"paths\":{},"
                + "\"components\":{\"schemas\":{\"S\":{\"type\":\"object\",\"properties\":{" + props + "}}}}}";
        OpenApiSpecFetcher fetcher = mock(OpenApiSpecFetcher.class);
        when(fetcher.fetchSpec(anyString(), any()))
                .thenAnswer(invocation -> new OpenApiSpecFetcher.FetchedSpec("{\"type\":\"string\"}", invocation.getArgument(0)));

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> OpenApiRefBundler.bundle(spec, null, fetcher));
        assertTrue(e.getMessage().contains("more than " + OpenApiRefBundler.MAX_REMOTE_DOCUMENTS), e.getMessage());
    }

    @Test
    @DisplayName("a referenced document with a file: $ref is refused like a downloaded spec")
    void referencedDocumentHeldToDownloadedRules() {
        OpenApiSpecFetcher fetcher = fetcherServing(Map.of("https://example.com/defs.json", "{\"Pet\":{\"$ref\":\"file:///etc/passwd\"}}"));

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> OpenApiRefBundler.bundle(specReferencing("https://example.com/defs.json#/Pet"), null, fetcher));
        assertTrue(e.getMessage().contains("external $ref"), e.getMessage());
    }

    @Test
    @DisplayName("a fragment that points at nothing is refused")
    void danglingFragmentRefused() {
        OpenApiSpecFetcher fetcher = fetcherServing(Map.of("https://example.com/defs.json", "{\"Pet\":{}}"));

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> OpenApiRefBundler.bundle(specReferencing("https://example.com/defs.json#/Missing"), null, fetcher));
        assertTrue(e.getMessage().contains("points at nothing"), e.getMessage());
    }

    private static String specWithMapping(String mappingValue) {
        return """
                {"openapi":"3.0.0","info":{"title":"T","version":"1"},"paths":{},
                 "components":{"schemas":{"Pet":{"type":"object","properties":{"kind":{"type":"string"}},
                   "discriminator":{"propertyName":"kind","mapping":{"dog":"%s"}}},
                   "Dog":{"type":"object"}}}}
                """.formatted(mappingValue);
    }

    @Test
    @DisplayName("a discriminator mapping to a remote schema is refused before parsing: it is not a $ref, but the parser fetches it")
    void remoteDiscriminatorMappingRefused() {
        // SchemaProcessor.processDiscriminatorSchema turns each mapping value into a
        // schema $ref and resolves it - a fetch the $ref walk alone did not see.
        OpenApiSpecFetcher fetcher = mock(OpenApiSpecFetcher.class);
        for (String value : new String[]{"http://169.254.169.254/latest/dog.json", "https://evil.example/dog.json#/Dog", "dog.yaml"}) {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> McpApiToolBuilder.parseSpec(specWithMapping(value), fetcher), value);
            assertTrue(e.getMessage().contains("discriminator mapping"), e.getMessage());
        }
        verify(fetcher, never()).fetchSpec(anyString(), any());
    }

    @Test
    @DisplayName("an internal discriminator mapping - a #/ reference or a bare component name - still parses")
    void internalDiscriminatorMappingKept() {
        OpenApiSpecFetcher fetcher = mock(OpenApiSpecFetcher.class);
        assertEquals("#/components/schemas/Dog", McpApiToolBuilder.parseSpec(specWithMapping("#/components/schemas/Dog"), fetcher)
                .getComponents().getSchemas().get("Pet").getDiscriminator().getMapping().get("dog"));
        assertEquals("Dog", McpApiToolBuilder.parseSpec(specWithMapping("Dog"), fetcher)
                .getComponents().getSchemas().get("Pet").getDiscriminator().getMapping().get("dog"));
        verify(fetcher, never()).fetchSpec(anyString(), any());
    }

    @Test
    @DisplayName("backstop: handed a remote $ref directly, the parser refuses it from its block list, before any DNS lookup")
    void parserBlockListRefusesEveryHost() {
        // Bypasses the bundler on purpose: if a reference-bearing field were ever
        // missed, this is what the parser does with it. The .invalid host cannot
        // resolve, so a DNS failure would read "Failed to resolve IP"; the deny list
        // is checked first and says so instead.
        String spec = specReferencing("https://refs.example.invalid/defs.json#/Pet");
        for (String version : new String[]{"3.0.0", "3.1.0"}) {
            SwaggerParseResult result = new OpenAPIV3Parser().readContents(spec.replace("3.0.0", version), null,
                    McpApiToolBuilder.parseOptions());
            String messages = String.valueOf(result.getMessages());
            assertTrue(messages.contains("explicit denylist"), version + ": " + messages);
            assertFalse(messages.contains("Failed to resolve IP"), version + ": " + messages);
        }
    }

    @Test
    @DisplayName("the bundled output is capped while it is written: a large value referenced many times is refused")
    void serializedOutputCapped() {
        // Inlining shares the referenced node, so the node cap does not see this; the
        // serialized size does.
        String defs = "{\"Big\":{\"type\":\"string\",\"description\":\"" + "x".repeat(20_000) + "\"}}";
        OpenApiSpecFetcher fetcher = fetcherServing(Map.of("https://example.com/defs.json", defs));
        StringBuilder props = new StringBuilder();
        for (int i = 0; i < 10; i++) {
            props.append(i == 0 ? "" : ",").append("\"p").append(i).append("\":{\"$ref\":\"https://example.com/defs.json#/Big\"}");
        }
        String spec = "{\"openapi\":\"3.0.0\",\"info\":{\"title\":\"T\",\"version\":\"1\"},\"paths\":{},"
                + "\"components\":{\"schemas\":{\"S\":{\"type\":\"object\",\"properties\":{" + props + "}}}}}";

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> OpenApiRefBundler.bundle(spec, null, fetcher, 100_000));
        assertTrue(e.getMessage().contains("larger than 100000 characters"), e.getMessage());
        assertTrue(OpenApiRefBundler.bundle(spec, null, fetcher).length() > 200_000, "the default cap admits it");
    }

    @Test
    @DisplayName("a relative or # reference under an $id that changes the base is refused, not resolved against the wrong document")
    void relativeRefUnderForeignIdRefused() {
        OpenApiSpecFetcher fetcher = fetcherServing(Map.of("https://schemas.example/v2/Pet.json", "{\"type\":\"string\"}"));
        String template = """
                {"openapi":"3.1.0","info":{"title":"T","version":"1"},"paths":{},
                 "components":{"schemas":{"S":{"$id":"%s","properties":{"p":{"$ref":"%s"}}}}}}
                """;

        for (String ref : new String[]{"Pet.json", "#/components/schemas/X"}) {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> OpenApiRefBundler.bundle(template.formatted("https://schemas.example/v2/", ref),
                            "https://docs.example/v1/openapi.json", fetcher),
                    ref);
            assertTrue(e.getMessage().contains("$id changes the base"), e.getMessage());
        }
        // an absolute reference needs no base
        assertTrue(OpenApiRefBundler.bundle(template.formatted("https://schemas.example/v2/", "https://schemas.example/v2/Pet.json"),
                "https://docs.example/v1/openapi.json", fetcher).contains("\"type\":\"string\""));
        // an $id naming the document itself, or a fragment, changes nothing
        assertTrue(OpenApiRefBundler.bundle(template.formatted("https://docs.example/v1/openapi.json", "#/components/schemas/X"),
                "https://docs.example/v1/openapi.json", fetcher).contains("#/components/schemas/X"));
        assertTrue(OpenApiRefBundler.bundle(template.formatted("#anchor", "#/components/schemas/X"), null, fetcher)
                .contains("#/components/schemas/X"));
    }

    @Test
    @DisplayName("an $id ABOVE the referenced fragment changes its base too: its relative $ref is refused, not fetched beside the document")
    void idAboveTheFragmentIsHonoured() {
        String defs = "{\"$id\":\"https://schemas.example/v2/\",\"properties\":{\"p\":{\"$ref\":\"Pet.json\"}}}";
        OpenApiSpecFetcher fetcher = fetcherServing(Map.of("https://docs.example/v1/defs.json", defs,
                "https://docs.example/v1/Pet.json", "{\"type\":\"string\"}"));

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> OpenApiRefBundler.bundle(specReferencing("https://docs.example/v1/defs.json#/properties/p"), null, fetcher));

        assertTrue(e.getMessage().contains("$id changes the base"), e.getMessage());
        verify(fetcher, never()).fetchSpec(eq("https://docs.example/v1/Pet.json"), any());
    }

    @Test
    @DisplayName("properties beside a $ref and on its target are united, so the argument schema keeps the target's required property")
    void siblingPropertiesAreUnitedThroughTheArgumentConverter() {
        String defs = "{\"Thing\":{\"type\":\"object\",\"required\":[\"a\"],"
                + "\"properties\":{\"a\":{\"type\":\"string\",\"maxLength\":50},\"shared\":{\"type\":\"string\",\"maxLength\":40}}}}";
        OpenApiSpecFetcher fetcher = fetcherServing(Map.of("https://example.com/defs.json", defs));
        String spec = """
                {"openapi":"3.1.0","info":{"title":"T","version":"1"},"paths":{},
                 "components":{"schemas":{"S":{"$ref":"https://example.com/defs.json#/Thing",
                   "properties":{"b":{"type":"integer"},"shared":{"type":"string","maxLength":10}}}}}}
                """;

        OpenAPI openAPI = McpApiToolBuilder.parseSpec(spec, fetcher);
        Map<String, Object> converted = OpenApiArgumentSchemas.bodySchema(openAPI.getComponents().getSchemas().get("S"), openAPI);

        Map<?, ?> properties = (Map<?, ?>) converted.get("properties");
        assertTrue(properties.containsKey("a") && properties.containsKey("b"), converted.toString());
        assertEquals(10, ((Number) ((Map<?, ?>) properties.get("shared")).get("maxLength")).intValue(),
                "a property both define keeps the stricter bound");
        assertTrue(((List<?>) converted.get("required")).contains("a"), converted.toString());
    }

    @Test
    @DisplayName("bounds beside a $ref and on its target both apply: the stricter value is kept")
    void siblingConstraintsKeepTheStricterBound() throws Exception {
        String defs = "{\"Name\":{\"type\":\"string\",\"maxLength\":100,\"minLength\":1,\"description\":\"target\","
                + "\"enum\":[\"a\",\"b\",\"c\"],\"required\":[\"x\"]}}";
        OpenApiSpecFetcher fetcher = fetcherServing(Map.of("https://example.com/defs.json", defs));
        String spec = """
                {"openapi":"3.1.0","info":{"title":"T","version":"1"},"paths":{},
                 "components":{"schemas":{"S":{"type":"object","properties":{
                   "tight":{"$ref":"https://example.com/defs.json#/Name","maxLength":10,"minLength":0,"description":"holder",
                            "enum":["b","c","d"],"required":["y"]},
                   "loose":{"$ref":"https://example.com/defs.json#/Name","maxLength":200}}}}}}
                """;

        JsonNode properties = JSON.readTree(OpenApiRefBundler.bundle(spec, null, fetcher)).at("/components/schemas/S/properties");

        JsonNode tight = properties.get("tight");
        assertEquals(10, tight.get("maxLength").asInt(), "the holder's smaller maximum");
        assertEquals(1, tight.get("minLength").asInt(), "the target's larger minimum");
        assertEquals("holder", tight.get("description").asText());
        assertEquals("[\"b\",\"c\"]", tight.get("enum").toString());
        assertEquals("[\"x\",\"y\"]", tight.get("required").toString());
        assertEquals(100, properties.get("loose").get("maxLength").asInt(), "a looser holder bound does not widen the target's");
    }

    @Test
    @DisplayName("a $ref inside example, default or extension data is a value: kept as written, never fetched")
    void refInsideLiteralDataIsNotFetched() throws Exception {
        OpenApiSpecFetcher fetcher = fetcherServing(Map.of("https://example.com/defs.json", "{\"Pet\":{\"type\":\"string\"}}"));
        String spec = """
                {"openapi":"3.1.0","info":{"title":"T","version":"1"},"paths":{},
                 "components":{"schemas":{"S":{"type":"object",
                   "example":{"$ref":"https://example.com/value.json"},
                   "default":{"$ref":"https://example.com/default.json"},
                   "examples":[{"$ref":"https://example.com/listed.json"}],
                   "x-meta":{"$ref":"https://example.com/extension.json"},
                   "properties":{"example":{"$ref":"https://example.com/defs.json#/Pet"}}}}}}
                """;

        JsonNode schema = JSON.readTree(OpenApiRefBundler.bundle(spec, null, fetcher)).at("/components/schemas/S");

        assertEquals("https://example.com/value.json", schema.at("/example/$ref").asText(), "the example payload is preserved");
        assertEquals("https://example.com/extension.json", schema.at("/x-meta/$ref").asText());
        assertEquals("string", schema.at("/properties/example/type").asText(), "a PROPERTY named example is still a schema");
        verify(fetcher, times(1)).fetchSpec(anyString(), any());
        verify(fetcher).fetchSpec(eq("https://example.com/defs.json"), any());

        // with nothing else to inline, the literal ref neither triggers a fetch nor a
        // refusal
        String onlyLiteral = "{\"openapi\":\"3.0.0\",\"info\":{\"title\":\"T\",\"version\":\"1\"},\"paths\":{},"
                + "\"components\":{\"schemas\":{\"S\":{\"type\":\"object\",\"example\":{\"$ref\":\"https://example.com/value.json\"}}}}}";
        OpenApiSpecFetcher untouched = mock(OpenApiSpecFetcher.class);
        assertSame(onlyLiteral, OpenApiRefBundler.bundle(onlyLiteral, null, untouched));
        verify(untouched, never()).fetchSpec(anyString(), any());
    }

    @Test
    @DisplayName("an x- extension of the Paths or Responses Object is data; an x- NAME in components.schemas is still resolved")
    void extensionsInMapsWithExtensionsAreData() throws Exception {
        OpenApiSpecFetcher fetcher = fetcherServing(Map.of("https://example.com/defs.json", "{\"Pet\":{\"type\":\"string\"}}"));
        String spec = """
                {"openapi":"3.1.0","info":{"title":"T","version":"1"},
                 "paths":{"x-note":{"$ref":"https://example.com/value.json"},
                   "/pets":{"get":{"responses":{"x-meta":{"$ref":"https://example.com/meta.json"},
                     "200":{"description":"ok"}}}}},
                 "components":{"schemas":{"x-foo":{"$ref":"https://example.com/defs.json#/Pet"}}}}
                """;

        JsonNode bundled = JSON.readTree(OpenApiRefBundler.bundle(spec, null, fetcher));

        assertEquals("https://example.com/value.json", bundled.at("/paths/x-note/$ref").asText(), "a Paths Object extension is kept");
        assertEquals("https://example.com/meta.json", bundled.at("/paths/~1pets/get/responses/x-meta/$ref").asText());
        assertEquals("string", bundled.at("/components/schemas/x-foo/type").asText(), "a schema NAMED x-foo is a schema");
        verify(fetcher, times(1)).fetchSpec(anyString(), any());
        verify(fetcher).fetchSpec(eq("https://example.com/defs.json"), any());
    }

    @Test
    @DisplayName("a discriminator mapping in a referenced document is moved into the root and rewritten to the moved schema")
    void remoteDiscriminatorMappingRelocated() throws Exception {
        String defs = """
                {"components":{"schemas":{
                  "Base":{"oneOf":[{"$ref":"#/components/schemas/Dog"}],
                          "discriminator":{"propertyName":"kind","mapping":{"dog":"#/components/schemas/Dog","cat":"Cat"}}},
                  "Dog":{"type":"object","properties":{"kind":{"type":"string"},"bark":{"type":"boolean"}}},
                  "Cat":{"type":"object","properties":{"kind":{"type":"string"}}}}}}
                """;
        OpenApiSpecFetcher fetcher = fetcherServing(Map.of("https://example.com/defs.json", defs));
        String spec = """
                {"openapi":"3.0.0","info":{"title":"T","version":"1"},"paths":{},
                 "components":{"schemas":{"Dog":{"type":"string"},
                   "Pet":{"$ref":"https://example.com/defs.json#/components/schemas/Base"}}}}
                """;

        JsonNode schemas = JSON.readTree(OpenApiRefBundler.bundle(spec, null, fetcher)).at("/components/schemas");

        JsonNode mapping = schemas.at("/Pet/discriminator/mapping");
        assertEquals("#/components/schemas/Dog_2", mapping.get("dog").asText(), "the root's own Dog keeps its name");
        assertEquals("#/components/schemas/Cat", mapping.get("cat").asText());
        assertEquals("boolean", schemas.at("/Dog_2/properties/bark/type").asText());
        assertEquals("string", schemas.at("/Cat/properties/kind/type").asText());
        assertEquals("string", schemas.at("/Dog/type").asText());
    }

    @Test
    @DisplayName("a Callback Reference Object is followed, in an operation and in components.callbacks; a Callback Object's extension stays data")
    void callbackReferencesAreFollowed() throws Exception {
        String callback = "{\"{$request.body#/url}\":{\"post\":{\"responses\":{\"200\":{\"description\":\"ok\"}}}}}";
        OpenApiSpecFetcher fetcher = fetcherServing(Map.of("https://example.com/cb.json", callback));
        String spec = """
                {"openapi":"3.0.0","info":{"title":"T","version":"1"},
                 "paths":{"/subscribe":{"post":{"responses":{"200":{"description":"ok"}},
                   "callbacks":{"onEvent":{"$ref":"https://example.com/cb.json"},
                                "inline":{"x-note":{"$ref":"https://example.com/data.json"},
                                          "{$request.body#/other}":{"post":{"responses":{"200":{"description":"ok"}}}}}}}}},
                 "components":{"callbacks":{"shared":{"$ref":"https://example.com/cb.json"}}}}
                """;

        JsonNode bundled = JSON.readTree(OpenApiRefBundler.bundle(spec, null, fetcher));

        JsonNode callbacks = bundled.at("/paths/~1subscribe/post/callbacks");
        assertTrue(callbacks.get("onEvent").has("{$request.body#/url}"), callbacks.toString());
        assertTrue(bundled.at("/components/callbacks/shared").has("{$request.body#/url}"), bundled.toString());
        assertEquals("https://example.com/data.json", callbacks.at("/inline/x-note/$ref").asText(), "a Callback Object extension is data");
        verify(fetcher, never()).fetchSpec(eq("https://example.com/data.json"), any());
    }

    @Test
    @DisplayName("a Link Object's constant requestBody and parameters are data; a Link Reference Object is followed")
    void linkPayloadsAreData() throws Exception {
        OpenApiSpecFetcher fetcher = fetcherServing(Map.of("https://example.com/links.json",
                "{\"Next\":{\"operationId\":\"create\",\"parameters\":{\"id\":\"$response.body#/id\"}}}"));
        String spec = """
                {"openapi":"3.0.3","info":{"title":"T","version":"1"},
                 "paths":{"/items":{"post":{"operationId":"create","responses":{"200":{"description":"ok",
                   "links":{"Constant":{"operationId":"create",
                              "requestBody":{"$ref":"https://example.com/payload.json"},
                              "parameters":{"filter":{"$ref":"https://example.com/param.json"}}},
                            "Shared":{"$ref":"https://example.com/links.json#/Next"}}}}}}},
                 "components":{"links":{"Kept":{"operationId":"create","requestBody":{"$ref":"https://example.com/payload.json"}}}}}
                """;

        JsonNode bundled = JSON.readTree(OpenApiRefBundler.bundle(spec, null, fetcher));

        JsonNode links = bundled.at("/paths/~1items/post/responses/200/links");
        assertEquals("https://example.com/payload.json", links.at("/Constant/requestBody/$ref").asText(), "a constant body is kept");
        assertEquals("https://example.com/param.json", links.at("/Constant/parameters/filter/$ref").asText());
        assertEquals("https://example.com/payload.json", bundled.at("/components/links/Kept/requestBody/$ref").asText());
        assertEquals("create", links.at("/Shared/operationId").asText(), "a Link Reference Object is resolved");
        verify(fetcher, times(1)).fetchSpec(anyString(), any());
        verify(fetcher).fetchSpec(eq("https://example.com/links.json"), any());
    }

    @Test
    @DisplayName("a query-only $ref keeps the base document's path")
    void queryOnlyRefKeepsTheBasePath() throws Exception {
        OpenApiSpecFetcher fetcher = fetcherServing(Map.of("https://docs.example/v1/openapi.json?part=pet",
                "{\"Pet\":{\"type\":\"string\"}}"));

        JsonNode bundled = JSON.readTree(OpenApiRefBundler.bundle(specReferencing("?part=pet#/Pet"),
                "https://docs.example/v1/openapi.json", fetcher));

        assertEquals("string", bundled.at("/paths/~1items/post/requestBody/content/application~1json/schema/type").asText());
        verify(fetcher).fetchSpec(eq("https://docs.example/v1/openapi.json?part=pet"), any());
    }

    @Test
    @DisplayName("an OpenAPI 3.0 bound is merged together with its exclusivity flag")
    void thirtyBoundsKeepTheirExclusivityFlag() throws Exception {
        String bound = """
                {"openapi":"3.0.3","info":{"title":"T","version":"1"},"paths":{},
                 "components":{"schemas":{"S":{"$ref":"https://example.com/defs.json#/N",%s}}}}
                """;
        OpenApiSpecFetcher fetcher = fetcherServing(Map.of("https://example.com/defs.json",
                "{\"N\":{\"type\":\"integer\",\"maximum\":10,\"exclusiveMaximum\":true,\"minimum\":0}}"));

        JsonNode equal = JSON.readTree(OpenApiRefBundler.bundle(bound.formatted("\"maximum\":10,\"exclusiveMaximum\":false"), null, fetcher))
                .at("/components/schemas/S");
        assertEquals(10, equal.get("maximum").asInt());
        assertTrue(equal.get("exclusiveMaximum").asBoolean(), "equal bounds stay exclusive when either is: " + equal);

        JsonNode looser = JSON.readTree(OpenApiRefBundler.bundle(bound.formatted("\"maximum\":20"), null, fetcher))
                .at("/components/schemas/S");
        assertEquals(10, looser.get("maximum").asInt());
        assertTrue(looser.get("exclusiveMaximum").asBoolean(), "the stricter bound brings its flag: " + looser);

        JsonNode tighter = JSON.readTree(OpenApiRefBundler.bundle(bound.formatted("\"maximum\":5"), null, fetcher))
                .at("/components/schemas/S");
        assertEquals(5, tighter.get("maximum").asInt());
        assertFalse(tighter.path("exclusiveMaximum").asBoolean(false), "an inclusive 5 is stricter than an exclusive 10: " + tighter);

        JsonNode flagOnly = JSON.readTree(OpenApiRefBundler.bundle(bound.formatted("\"exclusiveMinimum\":true"), null, fetcher))
                .at("/components/schemas/S");
        assertEquals(0, flagOnly.get("minimum").asInt());
        assertFalse(flagOnly.path("exclusiveMinimum").asBoolean(false), "a flag without its number bounds nothing: " + flagOnly);
    }

    @Test
    @DisplayName("relocating many mapped schemas that share a name stays linear")
    void manyRelocatedNamesAreAllocatedLinearly() {
        int count = 40_000;
        StringBuilder mapping = new StringBuilder();
        StringBuilder groups = new StringBuilder();
        for (int i = 0; i < count; i++) {
            mapping.append(i == 0 ? "" : ",").append("\"m").append(i).append("\":\"#/g").append(i).append("/S\"");
            groups.append(",\"g").append(i).append("\":{\"S\":{\"type\":\"object\"}}");
        }
        String defs = "{\"Base\":{\"type\":\"object\",\"discriminator\":{\"propertyName\":\"kind\",\"mapping\":{" + mapping + "}}}" + groups
                + "}";
        OpenApiSpecFetcher fetcher = fetcherServing(Map.of("https://example.com/defs.json", defs));
        String spec = "{\"openapi\":\"3.0.0\",\"info\":{\"title\":\"T\",\"version\":\"1\"},\"paths\":{},"
                + "\"components\":{\"schemas\":{\"Pet\":{\"$ref\":\"https://example.com/defs.json#/Base\"}}}}";

        String bundled = assertTimeoutPreemptively(Duration.ofSeconds(20), () -> OpenApiRefBundler.bundle(spec, null, fetcher));

        assertTrue(bundled.contains("\"S_" + count + "\""), "every mapped schema got its own name");
    }

    @Test
    @DisplayName("additionalProperties beside a $ref is a constraint: a holder's true does not lift the target's false")
    void additionalPropertiesFalseSurvivesTheSiblingMerge() throws Exception {
        String defs = "{\"Closed\":{\"type\":\"object\",\"properties\":{\"a\":{\"type\":\"string\"}},\"additionalProperties\":false},"
                + "\"Typed\":{\"type\":\"object\",\"additionalProperties\":{\"type\":\"string\"}}}";
        OpenApiSpecFetcher fetcher = fetcherServing(Map.of("https://example.com/defs.json", defs));
        String spec = """
                {"openapi":"3.1.0","info":{"title":"T","version":"1"},"paths":{},
                 "components":{"schemas":{
                   "S":{"$ref":"https://example.com/defs.json#/Closed","additionalProperties":true},
                   "T":{"$ref":"https://example.com/defs.json#/Typed","additionalProperties":true}}}}
                """;

        // The bundle itself keeps the stricter value under 3.1 ...
        JsonNode bundled = JSON.readTree(OpenApiRefBundler.bundle(spec, null, fetcher));
        assertFalse(bundled.at("/components/schemas/S/additionalProperties").asBoolean(true), bundled.toString());
        assertTrue(bundled.at("/components/schemas/T/additionalProperties").isObject(), "a schema beats true");

        // ... and through the converter, under 3.1 (where "false" arrives as a boolean
        // schema) and 3.0 (where it arrives as a Boolean) alike
        for (String version : new String[]{"3.1.0", "3.0.0"}) {
            OpenAPI openAPI = McpApiToolBuilder.parseSpec(spec.replace("3.1.0", version), fetcher);

            Map<String, Object> closed = OpenApiArgumentSchemas.bodySchema(openAPI.getComponents().getSchemas().get("S"), openAPI);
            assertEquals(Boolean.FALSE, closed.get("additionalProperties"), version + ": " + closed);
            Map<String, Object> open = OpenApiArgumentSchemas.bodySchema(openAPI.getComponents().getSchemas().get("T"), openAPI);
            assertEquals(Boolean.TRUE, open.get("additionalProperties"), version + ": a schema keeps today's true: " + open);
        }
    }

    @Test
    @DisplayName("a sibling property the target's additionalProperties forbids is dropped, refused when required, or merged with its schema")
    void siblingPropertiesAreIntersectedWithTheTargetsAdditionalProperties() {
        String defs = "{\"Closed\":{\"type\":\"object\",\"properties\":{\"a\":{\"type\":\"string\"}},\"additionalProperties\":false},"
                + "\"Typed\":{\"type\":\"object\",\"properties\":{\"a\":{\"type\":\"string\"}},"
                + "\"additionalProperties\":{\"type\":\"string\",\"maxLength\":5}}}";
        OpenApiSpecFetcher fetcher = fetcherServing(Map.of("https://example.com/defs.json", defs));
        String template = """
                {"openapi":"%s","info":{"title":"T","version":"1"},"paths":{},
                 "components":{"schemas":{
                   "Dropped":{"$ref":"https://example.com/defs.json#/Closed","properties":{"b":{"type":"integer"}}},
                   "Merged":{"$ref":"https://example.com/defs.json#/Typed","properties":{"b":{"type":"string","maxLength":50}}}}}}
                """;
        String conflict = """
                {"openapi":"%s","info":{"title":"T","version":"1"},"paths":{},
                 "components":{"schemas":{"S":{"$ref":"https://example.com/defs.json#/Closed",
                   "properties":{"b":{"type":"integer"}},"required":["b"]}}}}
                """;

        for (String version : new String[]{"3.1.0", "3.0.0"}) {
            OpenAPI openAPI = McpApiToolBuilder.parseSpec(template.formatted(version), fetcher);

            Map<String, Object> dropped = OpenApiArgumentSchemas.bodySchema(openAPI.getComponents().getSchemas().get("Dropped"), openAPI);
            Map<?, ?> droppedProperties = (Map<?, ?>) dropped.get("properties");
            assertTrue(droppedProperties.containsKey("a") && !droppedProperties.containsKey("b"), version + ": " + dropped);
            assertEquals(Boolean.FALSE, dropped.get("additionalProperties"), version + ": " + dropped);

            Map<String, Object> merged = OpenApiArgumentSchemas.bodySchema(openAPI.getComponents().getSchemas().get("Merged"), openAPI);
            Map<?, ?> b = (Map<?, ?>) ((Map<?, ?>) merged.get("properties")).get("b");
            assertEquals(5, ((Number) b.get("maxLength")).intValue(), version + ": the target's additionalProperties schema applies: " + merged);

            IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> McpApiToolBuilder.parseSpec(conflict.formatted(version), fetcher), version);
            assertTrue(e.getMessage().contains("no value can satisfy both"), e.getMessage());
        }
    }

    @Test
    @DisplayName("patternProperties are not evaluated: a closed target with patterns drops a sibling property, and refuses a required one")
    void patternPropertiesAreTakenToMatchNothing() {
        String defs = "{\"Patterned\":{\"type\":\"object\",\"properties\":{\"a\":{\"type\":\"string\"}},"
                + "\"patternProperties\":{\"^x\":{}},\"additionalProperties\":false}}";
        OpenApiSpecFetcher fetcher = fetcherServing(Map.of("https://example.com/defs.json", defs));
        String dropTemplate = """
                {"openapi":"%s","info":{"title":"T","version":"1"},"paths":{},
                 "components":{"schemas":{"S":{"$ref":"https://example.com/defs.json#/Patterned","properties":{"b":{"type":"integer"}}}}}}
                """;
        String requiredTemplate = """
                {"openapi":"%s","info":{"title":"T","version":"1"},"paths":{},
                 "components":{"schemas":{"S":{"$ref":"https://example.com/defs.json#/Patterned",
                   "properties":{"b":{"type":"integer"}},"required":["b"]}}}}
                """;

        for (String version : new String[]{"3.1.0", "3.0.0"}) {
            OpenAPI openAPI = McpApiToolBuilder.parseSpec(dropTemplate.formatted(version), fetcher);
            Map<String, Object> converted = OpenApiArgumentSchemas.bodySchema(openAPI.getComponents().getSchemas().get("S"), openAPI);
            Map<?, ?> properties = (Map<?, ?>) converted.get("properties");
            assertTrue(properties.containsKey("a") && !properties.containsKey("b"), version + ": b does not match ^x: " + converted);

            IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> McpApiToolBuilder.parseSpec(requiredTemplate.formatted(version), fetcher), version);
            assertTrue(e.getMessage().contains("patternProperties are not evaluated"), e.getMessage());
        }
    }

    @Test
    @DisplayName("a boolean property schema meets the other side's additionalProperties schema: true takes it, false is kept or refused")
    void booleanPropertySchemasAreIntersected() throws Exception {
        String defs = "{\"Typed\":{\"type\":\"object\",\"properties\":{\"a\":{\"type\":\"string\"}},"
                + "\"additionalProperties\":{\"type\":\"string\",\"maxLength\":5}}}";
        OpenApiSpecFetcher fetcher = fetcherServing(Map.of("https://example.com/defs.json", defs));
        String spec = """
                {"openapi":"3.1.0","info":{"title":"T","version":"1"},"paths":{},
                 "components":{"schemas":{"S":{"$ref":"https://example.com/defs.json#/Typed","properties":{"b":true,"c":false}%s}}}}
                """;

        JsonNode properties = JSON.readTree(OpenApiRefBundler.bundle(spec.formatted(""), null, fetcher)).at("/components/schemas/S/properties");

        assertEquals(5, properties.at("/b/maxLength").asInt(), "true is {}, so b takes the additionalProperties schema: " + properties);
        // false is kept: dropped, c would fall under the additionalProperties schema
        // and
        // {"c":"ok"} would pass
        assertTrue(properties.get("c").isBoolean() && !properties.get("c").asBoolean(), "c: false stays: " + properties);
        // 3.0 has no boolean schemas: the same constraint is written as {"not": {}}
        JsonNode properties30 = JSON.readTree(OpenApiRefBundler.bundle(spec.formatted("").replace("3.1.0", "3.0.0"), null, fetcher))
                .at("/components/schemas/S/properties");
        assertEquals("{\"not\":{}}", properties30.get("c").toString(), "3.0: " + properties30);

        // the argument contract leaves c out and closes, the one way it can forbid c
        for (String version : new String[]{"3.1.0", "3.0.0"}) {
            OpenAPI openAPI = McpApiToolBuilder.parseSpec(spec.formatted("").replace("3.1.0", version), fetcher);
            Map<String, Object> converted = OpenApiArgumentSchemas.bodySchema(openAPI.getComponents().getSchemas().get("S"), openAPI);
            Map<?, ?> convertedProperties = (Map<?, ?>) converted.get("properties");
            assertFalse(convertedProperties.containsKey("c"), version + ": " + converted);
            assertEquals(Boolean.FALSE, converted.get("additionalProperties"), version + ": " + converted);
        }
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> OpenApiRefBundler.bundle(spec.formatted(",\"required\":[\"c\"]"), null, fetcher));
        assertTrue(e.getMessage().contains("whose schema is false"), e.getMessage());
    }

    @Test
    @DisplayName("dropping many forbidden sibling properties beside a long required list is linear")
    void forbiddenPropertiesAgainstLongRequiredListIsLinear() throws Exception {
        String defs = "{\"Closed\":{\"type\":\"object\",\"properties\":{\"a\":{\"type\":\"string\"}},\"additionalProperties\":false}}";
        OpenApiSpecFetcher fetcher = fetcherServing(Map.of("https://example.com/defs.json", defs));
        StringBuilder props = new StringBuilder();
        StringBuilder required = new StringBuilder();
        for (int i = 0; i < 40_000; i++) {
            props.append(i == 0 ? "" : ",").append("\"p").append(i).append("\":{\"type\":\"string\"}");
            required.append(i == 0 ? "" : ",").append("\"q").append(i).append('"');
        }
        String spec = "{\"openapi\":\"3.1.0\",\"info\":{\"title\":\"T\",\"version\":\"1\"},\"paths\":{},\"components\":{\"schemas\":{\"S\":"
                + "{\"$ref\":\"https://example.com/defs.json#/Closed\",\"properties\":{" + props + "},\"required\":[" + required + "]}}}}";

        String bundled = assertTimeoutPreemptively(Duration.ofSeconds(10), () -> OpenApiRefBundler.bundle(spec, null, fetcher));

        JsonNode properties = JSON.readTree(bundled).at("/components/schemas/S/properties");
        assertEquals(1, properties.size(), "every sibling property is forbidden by the target");
    }

    @Test
    @DisplayName("merging properties beside many references to a schema with a large literal shares it, and the output cap refuses")
    void propertyMergeSharesLargeLiterals() {
        // Each holder's empty "properties" sibling makes the merge copy the target's
        // properties. A deep copy duplicated the 100,000-object example once per
        // reference - 200 million nodes on the heap - before the output cap ran.
        StringBuilder example = new StringBuilder();
        for (int i = 0; i < 100_000; i++) {
            example.append(i == 0 ? "" : ",").append("{\"a\":1}");
        }
        String defs = "{\"Big\":{\"type\":\"object\",\"properties\":{\"p\":{\"type\":\"array\",\"example\":[" + example + "]}}}}";
        OpenApiSpecFetcher fetcher = fetcherServing(Map.of("https://example.com/defs.json", defs));
        StringBuilder props = new StringBuilder();
        for (int i = 0; i < 1_000; i++) {
            props.append(i == 0 ? "" : ",").append("\"q").append(i)
                    .append("\":{\"$ref\":\"https://example.com/defs.json#/Big\",\"properties\":{}}");
        }
        String spec = "{\"openapi\":\"3.1.0\",\"info\":{\"title\":\"T\",\"version\":\"1\"},\"paths\":{},"
                + "\"components\":{\"schemas\":{\"S\":{\"type\":\"object\",\"properties\":{" + props + "}}}}}";

        IllegalArgumentException e = assertTimeoutPreemptively(Duration.ofSeconds(15),
                () -> assertThrows(IllegalArgumentException.class, () -> OpenApiRefBundler.bundle(spec, null, fetcher)));

        assertTrue(e.getMessage().contains("characters once its $refs are inlined"), e.getMessage());
    }

    @Test
    @DisplayName("intersecting two large enums is linear")
    void largeEnumIntersectionIsFast() throws Exception {
        StringBuilder target = new StringBuilder();
        StringBuilder holder = new StringBuilder();
        for (int i = 0; i < 100_000; i++) {
            target.append(i == 0 ? "" : ",").append("\"t").append(i).append('"');
            holder.append(i == 0 ? "" : ",").append("\"h").append(i).append('"');
        }
        OpenApiSpecFetcher fetcher = fetcherServing(
                Map.of("https://example.com/defs.json", "{\"E\":{\"type\":\"string\",\"enum\":[" + target + "]}}"));
        String spec = "{\"openapi\":\"3.1.0\",\"info\":{\"title\":\"T\",\"version\":\"1\"},\"paths\":{},\"components\":{\"schemas\":{\"S\":"
                + "{\"$ref\":\"https://example.com/defs.json#/E\",\"enum\":[" + holder + ",\"t7\"]}}}}";

        String bundled = assertTimeoutPreemptively(Duration.ofSeconds(10), () -> OpenApiRefBundler.bundle(spec, null, fetcher));

        assertEquals("[\"t7\"]", JSON.readTree(bundled).at("/components/schemas/S/enum").toString());
    }

    @Test
    @DisplayName("a redirected document counts once toward the document cap")
    void redirectAliasesCountOnce() {
        OpenApiSpecFetcher fetcher = mock(OpenApiSpecFetcher.class);
        when(fetcher.fetchSpec(anyString(), any())).thenAnswer(invocation -> {
            String url = invocation.getArgument(0);
            return new OpenApiSpecFetcher.FetchedSpec("{\"type\":\"string\"}", url.replace("/s", "/moved/s"));
        });
        StringBuilder props = new StringBuilder();
        int documents = OpenApiRefBundler.MAX_REMOTE_DOCUMENTS - 2;
        for (int i = 0; i < documents; i++) {
            props.append(i == 0 ? "" : ",").append("\"p").append(i).append("\":{\"$ref\":\"https://example.com/s").append(i).append(".json\"}");
        }
        String spec = "{\"openapi\":\"3.0.0\",\"info\":{\"title\":\"T\",\"version\":\"1\"},\"paths\":{},"
                + "\"components\":{\"schemas\":{\"S\":{\"type\":\"object\",\"properties\":{" + props + "}}}}}";

        // 30 documents, each stored under its requested and its final URL: within the
        // cap.
        assertTrue(OpenApiRefBundler.bundle(spec, null, fetcher).contains("\"p29\""));
    }

    @Test
    @DisplayName("a textual $id is removed, so no schema base can send the parser to the network")
    void schemaIdRemoved() {
        String spec = """
                {"openapi":"3.1.0","info":{"title":"T","version":"1"},"paths":{},
                 "components":{"schemas":{"S":{"$id":"https://example.com/s/","type":"object"}}}}
                """;
        String bundled = OpenApiRefBundler.bundle(spec, null, mock(OpenApiSpecFetcher.class));
        assertTrue(!bundled.contains("$id") && bundled.contains("\"type\":\"object\""), bundled);
    }

    // --- review follow-ups ---

    @Test
    @DisplayName("a property both sides declare: a boolean true does not replace the other side's schema, false stays forbidden")
    void booleanPropertySchemasIntersect() throws Exception {
        String defs = "{\"T\":{\"type\":\"object\",\"properties\":{\"p\":{\"type\":\"string\"},\"q\":{\"type\":\"string\"}}}}";
        OpenApiSpecFetcher fetcher = fetcherServing(Map.of("https://example.com/defs.json", defs));
        String spec = """
                {"openapi":"3.1.0","info":{"title":"T","version":"1"},"paths":{},
                 "components":{"schemas":{"S":{"$ref":"https://example.com/defs.json#/T","properties":{"p":true,"q":false}}}}}
                """;

        JsonNode bundled = JSON.readTree(OpenApiRefBundler.bundle(spec, null, fetcher));
        assertEquals("string", bundled.at("/components/schemas/S/properties/p/type").asText(), bundled.toString());
        assertTrue(bundled.at("/components/schemas/S/properties/q").isBoolean()
                && !bundled.at("/components/schemas/S/properties/q").asBoolean(), bundled.toString());
    }

    @Test
    @DisplayName("enums with no value in common are refused, not turned into an unrestricted argument")
    void disjointEnumsAreRefused() {
        String defs = "{\"Status\":{\"type\":\"string\",\"enum\":[\"draft\"]}}";
        OpenApiSpecFetcher fetcher = fetcherServing(Map.of("https://example.com/defs.json", defs));
        String spec = """
                {"openapi":"3.1.0","info":{"title":"T","version":"1"},"paths":{},
                 "components":{"schemas":{"S":{"$ref":"https://example.com/defs.json#/Status","enum":["published"]}}}}
                """;

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> OpenApiRefBundler.bundle(spec, null, fetcher));
        assertTrue(e.getMessage().contains("no value can satisfy both"), e.getMessage());
    }

    @Test
    @DisplayName("a $ref to a schema of true keeps its siblings: true is {}, not a pass for every value")
    void aTrueTargetKeepsItsSiblings() throws Exception {
        OpenApiSpecFetcher fetcher = fetcherServing(Map.of("https://example.com/any.json", "true"));
        String spec = """
                {"openapi":"3.1.0","info":{"title":"T","version":"1"},"paths":{},
                 "components":{"schemas":{"S":{"type":"object","properties":{
                   "p":{"$ref":"https://example.com/any.json","type":"string","maxLength":3}}}}}}
                """;

        JsonNode p = JSON.readTree(OpenApiRefBundler.bundle(spec, null, fetcher)).at("/components/schemas/S/properties/p");
        assertEquals("string", p.path("type").asText(), p.toString());
        assertEquals(3, p.path("maxLength").asInt(), p.toString());

        OpenAPI openAPI = McpApiToolBuilder.parseSpec(spec, fetcher);
        Map<String, Object> converted = OpenApiArgumentSchemas.bodySchema(openAPI.getComponents().getSchemas().get("S"), openAPI);
        Map<?, ?> argument = (Map<?, ?>) ((Map<?, ?>) converted.get("properties")).get("p");
        assertEquals("string", argument.get("type"), converted.toString());
        assertEquals(3, argument.get("maxLength"), converted.toString());
    }

    @Test
    @DisplayName("enum values are intersected under JSON Schema equality: 1 and 1.0 are one value, at any depth")
    void enumIntersectionUsesJsonSchemaEquality() throws Exception {
        String defs = """
                {"N":{"type":"number","enum":[1,2.5]},
                 "O":{"enum":[{"a":1,"b":[2,"x"]},1]},
                 "D":{"type":"number","enum":[1]}}
                """;
        OpenApiSpecFetcher fetcher = fetcherServing(Map.of("https://example.com/defs.json", defs));
        String spec = """
                {"openapi":"3.1.0","info":{"title":"T","version":"1"},"paths":{},
                 "components":{"schemas":{
                   "N":{"$ref":"https://example.com/defs.json#/N","enum":[1.0,25e-1,3]},
                   "O":{"$ref":"https://example.com/defs.json#/O","enum":[{"b":[2.00,"x"],"a":1e0},"1"]}}}}
                """;

        JsonNode bundled = JSON.readTree(OpenApiRefBundler.bundle(spec, null, fetcher));
        assertEquals(2, bundled.at("/components/schemas/N/enum").size(), bundled.toString());
        assertEquals(1, bundled.at("/components/schemas/O/enum").size(), "\"1\" is a string, not the number 1: " + bundled);

        // Genuinely disjoint numbers are still refused.
        String disjoint = spec.replace("\"N\":{\"$ref\":\"https://example.com/defs.json#/N\",\"enum\":[1.0,25e-1,3]}",
                "\"N\":{\"$ref\":\"https://example.com/defs.json#/D\",\"enum\":[1.5,2]}");
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> OpenApiRefBundler.bundle(disjoint, null, fetcher));
        assertTrue(e.getMessage().contains("no value can satisfy both"), e.getMessage());
    }

    @Test
    @DisplayName("the aggregate cap counts the bytes downloaded, not UTF-16 characters")
    void aggregateCapCountsBytes() {
        long eachBytes = OpenApiSpecFetcher.MAX_SPEC_BYTES / 2 + 1;
        OpenApiSpecFetcher fetcher = mock(OpenApiSpecFetcher.class);
        when(fetcher.fetchSpec(anyString(), any()))
                .thenAnswer(invocation -> new OpenApiSpecFetcher.FetchedSpec("{\"type\":\"string\"}", invocation.getArgument(0), eachBytes));
        String spec = """
                {"openapi":"3.1.0","info":{"title":"T","version":"1"},"paths":{},
                 "components":{"schemas":{"S":{"type":"object","properties":{
                   "a":{"$ref":"https://example.com/a.json"},"b":{"$ref":"https://example.com/b.json"}}}}}}
                """;

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> OpenApiRefBundler.bundle(spec, null, fetcher));
        assertTrue(e.getMessage().contains("bytes together"), e.getMessage());
    }

    @Test
    @DisplayName("a $ref inside a referenced document's example payload is data: the import is not refused")
    void exampleRefInAReferencedDocumentIsData() throws Exception {
        String defs = "{\"Pet\":{\"type\":\"object\",\"example\":{\"$ref\":\"customer-record:42\"}}}";
        OpenApiSpecFetcher fetcher = fetcherServing(Map.of("https://example.com/defs.json", defs));
        String spec = """
                {"openapi":"3.1.0","info":{"title":"T","version":"1"},"paths":{},
                 "components":{"schemas":{"S":{"$ref":"https://example.com/defs.json#/Pet"}}}}
                """;

        JsonNode bundled = JSON.readTree(OpenApiRefBundler.bundle(spec, null, fetcher));
        assertEquals("customer-record:42", bundled.at("/components/schemas/S/example/$ref").asText(), bundled.toString());
        // A structural one is still refused.
        OpenApiSpecFetcher refusing = fetcherServing(Map.of("https://example.com/defs.json", "{\"Pet\":{\"$ref\":\"customer-record:42\"}}"));
        assertThrows(IllegalArgumentException.class, () -> OpenApiRefBundler.bundle(spec, null, refusing));
    }

    @Test
    @DisplayName("a referenced Link Object's constant payload is data, whether it sits in a links map or is the whole document")
    void remoteLinkPayloadsAreData() throws Exception {
        OpenApiSpecFetcher fetcher = fetcherServing(Map.of(
                "https://example.com/links.json",
                "{\"Next\":{\"operationId\":\"create\",\"requestBody\":{\"$ref\":\"file:///etc/passwd\"},"
                        + "\"parameters\":{\"p\":{\"$ref\":\"https://example.com/param.json\"}}}}",
                "https://example.com/link.json",
                "{\"operationId\":\"create\",\"requestBody\":{\"$ref\":\"https://example.com/payload.json\"}}"));
        String spec = """
                {"openapi":"3.0.3","info":{"title":"T","version":"1"},
                 "paths":{"/items":{"post":{"operationId":"create","responses":{"200":{"description":"ok",
                   "links":{"Mapped":{"$ref":"https://example.com/links.json#/Next"},
                            "Whole":{"$ref":"https://example.com/link.json"}}}}}}}}
                """;

        JsonNode bundled = JSON.readTree(OpenApiRefBundler.bundle(spec, null, fetcher));

        JsonNode links = bundled.at("/paths/~1items/post/responses/200/links");
        assertEquals("file:///etc/passwd", links.at("/Mapped/requestBody/$ref").asText(), "a constant body is sent, not read");
        assertEquals("https://example.com/param.json", links.at("/Mapped/parameters/p/$ref").asText());
        assertEquals("https://example.com/payload.json", links.at("/Whole/requestBody/$ref").asText());
        verify(fetcher, times(2)).fetchSpec(anyString(), any());
    }

    @Test
    @DisplayName("a discriminator mapping label may be \"$ref\": it is a label, and its value is still checked")
    void discriminatorMappingKeysAreLabels() throws Exception {
        String spec = """
                {"openapi":"3.0.3","info":{"title":"T","version":"1"},"paths":{},
                 "components":{"schemas":{"Pet":{"type":"object","properties":{"kind":{"type":"string"},
                     "name":{"$ref":"https://example.com/defs.json#/Name"}},
                   "discriminator":{"propertyName":"kind","mapping":{"$ref":"%s"}}},
                   "Dog":{"type":"object"}}}}
                """;
        OpenApiSpecFetcher fetcher = fetcherServing(Map.of("https://example.com/defs.json", "{\"Name\":{\"type\":\"string\"}}"));

        JsonNode bundled = JSON.readTree(OpenApiRefBundler.bundle(spec.formatted("Dog"), "https://example.com/openapi.json", fetcher));

        assertEquals("Dog", bundled.at("/components/schemas/Pet/discriminator/mapping/$ref").asText());
        assertEquals("string", bundled.at("/components/schemas/Pet/properties/name/type").asText());
        verify(fetcher).fetchSpec(eq("https://example.com/defs.json"), any());
        verify(fetcher, times(1)).fetchSpec(anyString(), any());

        OpenApiSpecFetcher refusing = fetcherServing(Map.of("https://example.com/defs.json", "{\"Name\":{\"type\":\"string\"}}"));
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> OpenApiRefBundler.bundle(spec.formatted("https://evil.example/dog.json"), "https://example.com/openapi.json", refusing));
        assertTrue(e.getMessage().contains("discriminator mapping"), e.getMessage());
        verify(refusing, never()).fetchSpec(eq("https://evil.example/dog.json"), any());
    }

    @Test
    @DisplayName("an empty $ref is the current document, not its directory")
    void emptyRefIsTheCurrentDocument() throws Exception {
        OpenApiSpecFetcher fetcher = mock(OpenApiSpecFetcher.class);

        JsonNode bundled = JSON.readTree(OpenApiRefBundler.bundle(specReferencing(""), "https://docs.example/v1/openapi.json", fetcher));

        assertEquals("#", bundled.at("/paths/~1items/post/requestBody/content/application~1json/schema/$ref").asText());
        verify(fetcher, never()).fetchSpec(anyString(), any());
    }
}
