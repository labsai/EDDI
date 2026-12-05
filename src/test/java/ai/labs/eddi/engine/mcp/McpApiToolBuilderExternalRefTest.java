/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.mcp;

import com.sun.net.httpserver.HttpServer;
import io.swagger.v3.core.util.Yaml;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An inline OpenAPI spec may not point a {@code $ref} at the server's
 * filesystem. swagger-parser, asked to resolve, read such references on its own
 * — relative to the working directory or by absolute path — and what it read
 * surfaced in the generated httpcalls config. The guard itself is
 * {@link McpApiToolBuilder#rejectUnsafeInlineRefs(String)}; these cases pin the
 * paths around it that {@code McpApiToolBuilderTest} does not: specs too large
 * for the YAML loader, unreadable specs, remote specs, and local references
 * that must keep resolving.
 */
@DisplayName("McpApiToolBuilder — external $ref in inline specs")
class McpApiToolBuilderExternalRefTest {

    /**
     * The ref is JSON-escaped. A Windows temp path is full of backslashes, and
     * spliced in raw they are invalid JSON escapes: the raw-text pass still refused
     * such a spec, but the decoded-tree pass could not build a tree at all, so a
     * case resting on that pass alone failed on Windows with "could not be parsed"
     * instead of ever reaching the reference.
     */
    private static String specReferencing(String ref) {
        ref = ref.replace("\\", "\\\\");
        return """
                {"openapi":"3.0.0","info":{"title":"T","version":"1"},
                 "paths":{"/items":{"post":{"operationId":"create",
                   "requestBody":{"content":{"application/json":{"schema":{"$ref":"%s"}}}},
                   "responses":{"200":{"description":"ok"}}}}}}
                """.formatted(ref);
    }

    @Test
    @DisplayName("a reference to a file on the server is refused, and the file is never read")
    void localFileReferenceRefused(@TempDir Path dir) throws Exception {
        Path secret = dir.resolve("secret.yaml");
        Files.writeString(secret, "type: object\ndescription: SERVER-FILE-CONTENT\n");

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> McpApiToolBuilder.parseSpec(specReferencing(secret.toAbsolutePath().toString())));
        assertTrue(e.getMessage().contains("external $ref"), e.getMessage());
    }

    @Test
    @DisplayName("a JSON spec too large for the YAML loader is still scanned, and its file reference refused")
    void oversizedJsonSpecIsStillScanned(@TempDir Path dir) throws Exception {
        // snakeyaml refuses documents over 3,145,728 code points. The scan used to
        // read everything as YAML and wave a spec through when that failed, while
        // swagger-parser reads {-prefixed input with its unlimited JSON mapper and
        // then resolved the reference: the file's content landed in the model.
        Path secret = dir.resolve("secret.yaml");
        Files.writeString(secret, "type: object\ndescription: SERVER-FILE-CONTENT\n");
        String small = specReferencing(secret.toAbsolutePath().toString()).trim();
        String big = small.substring(0, small.length() - 1) + ", \"x-pad\": \"" + "a".repeat(3_300_000) + "\"}";

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> McpApiToolBuilder.parseSpec(big));
        assertTrue(e.getMessage().contains("external $ref"), e.getMessage());
    }

    @Test
    @DisplayName("an escaped $ref key in a JSON spec too large for the YAML loader is still found")
    void oversizedJsonSpecWithEscapedKeyIsStillScanned(@TempDir Path dir) throws Exception {
        // The raw-text pass cannot see an escaped key, so this one rests on the
        // decoded tree alone — which, past snakeyaml's limit, must still be built.
        Path secret = dir.resolve("secret.yaml");
        Files.writeString(secret, "type: object\ndescription: SERVER-FILE-CONTENT\n");
        String small = specReferencing(secret.toAbsolutePath().toString()).trim().replace("\"$ref\"", "\"\\" + "u0024ref\"");
        String big = small.substring(0, small.length() - 1) + ", \"x-pad\": \"" + "a".repeat(3_300_000) + "\"}";

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> McpApiToolBuilder.parseSpec(big));
        assertTrue(e.getMessage().contains("external $ref"), e.getMessage());
    }

    @Test
    @DisplayName("a DOWNLOADED spec may not name a file: or classpath: reference, but its relative references stay")
    void downloadedSpecRefusesSchemeRefsOnly() {
        assertThrows(IllegalArgumentException.class, () -> McpApiToolBuilder.rejectUnsafeRefs(specReferencing("file:///etc/passwd"), true));
        assertThrows(IllegalArgumentException.class,
                () -> McpApiToolBuilder.rejectUnsafeRefs(specReferencing("classpath:application.properties"), true));
        assertThrows(IllegalArgumentException.class, () -> McpApiToolBuilder.rejectUnsafeRefs(specReferencing("C:\\secret.yaml"), true));
        assertDoesNotThrow(() -> McpApiToolBuilder.rejectUnsafeRefs(specReferencing("./pet.yaml"), true));
        assertDoesNotThrow(() -> McpApiToolBuilder.rejectUnsafeRefs(specReferencing("/schemas/pet.json#/Pet"), true));
        assertDoesNotThrow(() -> McpApiToolBuilder.rejectUnsafeRefs(specReferencing("https://example.com/pet.json"), true));
        // the same relative ref is refused in an inline spec, which has no base URL
        assertThrows(IllegalArgumentException.class, () -> McpApiToolBuilder.rejectUnsafeRefs(specReferencing("./pet.yaml"), false));
    }

    @Test
    @DisplayName("a downloaded spec that only MENTIONS a file: ref in prose or a comment is not refused")
    void downloadedSpecProseIsNotARef() {
        String yaml = """
                openapi: 3.0.0
                # use $ref: file:///tmp/x for local testing
                info: {title: 'Use $ref: file:///tmp/schema.yaml for local testing', version: '1'}
                paths: {}
                """;
        assertDoesNotThrow(() -> McpApiToolBuilder.rejectUnsafeRefs(yaml, true));
        // an inline document keeps the stricter raw-text gate
        assertThrows(IllegalArgumentException.class, () -> McpApiToolBuilder.rejectUnsafeRefs(yaml, false));
    }

    @Test
    @DisplayName("a downloaded 3.1 schema whose $id is a file: base cannot turn relative refs into local reads")
    void downloadedSchemaIdFileBaseRefused() {
        String spec = """
                {"openapi":"3.1.0","info":{"title":"T","version":"1"},"paths":{},
                 "components":{"schemas":{"S":{"$id":"file:///etc/","$ref":"secret.yaml"}}}}
                """;
        assertThrows(IllegalArgumentException.class, () -> McpApiToolBuilder.rejectUnsafeRefs(spec, true));
        assertDoesNotThrow(() -> McpApiToolBuilder.rejectUnsafeRefs(spec.replace("file:///etc/", "https://example.com/s/"), true));
        assertDoesNotThrow(() -> McpApiToolBuilder.rejectUnsafeRefs(spec.replace("file:///etc/", "urn:example:s"), true));
    }

    @Test
    @DisplayName("a downloaded root checks its structure only: a $ref-shaped example value is data, a structural file: ref is refused")
    void downloadedRootChecksStructuralRefsOnly() {
        String spec = """
                {"openapi":"3.0.3","info":{"title":"T","version":"1"},
                 "paths":{"/items":{"post":{"operationId":"create",
                   "requestBody":{"content":{"application/json":{"schema":{"type":"object"},
                     "example":{"$ref":"customer-record:42"}}}},
                   "responses":{"200":{"description":"ok"}}}}}}
                """;
        assertDoesNotThrow(() -> McpApiToolBuilder.rejectUnsafeRefs(spec, true));
        // an inline document keeps the raw-text gate and the full decoded walk
        assertThrows(IllegalArgumentException.class, () -> McpApiToolBuilder.rejectUnsafeRefs(spec, false));
        // a structural reference with a local scheme is still refused
        assertThrows(IllegalArgumentException.class,
                () -> McpApiToolBuilder.rejectUnsafeRefs(spec.replace("{\"type\":\"object\"}", "{\"$ref\":\"file:///etc/passwd\"}"), true));
    }

    @Test
    @DisplayName("a spec the scan cannot read is refused, not waved through")
    void unreadableSpecFailsClosed() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> McpApiToolBuilder.rejectUnsafeInlineRefs("{\"openapi\": \"3.0.0\", \"paths\": {"));
        assertTrue(e.getMessage().contains("could not be parsed"), e.getMessage());
    }

    @Test
    @DisplayName("a REMOTE spec's file: references are refused, and the file is never read")
    void remoteSpecDoesNotResolveFileRefs(@TempDir Path dir) throws Exception {
        // Remote specs keep ref resolution (multi-file specs are legitimate there),
        // so this guards the assumption that makes that safe: swagger-parser
        // resolves a remote spec's refs against its http base and never opens a
        // file: URL. A library upgrade that changed this must fail here.
        Path secret = dir.resolve("secret.yaml");
        Files.writeString(secret, "type: object\ndescription: SERVER-FILE-CONTENT\n");
        String spec = specReferencing(secret.toUri().toString());
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/openapi.json", exchange -> {
            byte[] body = spec.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/openapi.json";
            // Refused before the parser sees it: the OpenAPI 3.1 resolver reads a file:
            // reference through a stream no limit applies to, so the downloaded
            // document is held to the inline rule for explicit non-http schemes.
            IllegalArgumentException refused = assertThrows(IllegalArgumentException.class, () -> McpApiToolBuilder.parseSpec(url));
            assertTrue(refused.getMessage().contains("Downloaded OpenAPI spec contains an external $ref"), refused.getMessage());
            assertFalse(String.valueOf(refused.getMessage()).contains("SERVER-FILE-CONTENT"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("relative and file: references are refused too")
    void otherExternalFormsRefused() {
        assertThrows(IllegalArgumentException.class, () -> McpApiToolBuilder.parseSpec(specReferencing("./secret.yaml")));
        assertThrows(IllegalArgumentException.class, () -> McpApiToolBuilder.parseSpec(specReferencing("file:///etc/passwd")));
    }

    @Test
    @DisplayName("YAML specs are checked the same way")
    void yamlSpecChecked() {
        String yaml = """
                openapi: 3.0.0
                info: {title: T, version: '1'}
                paths:
                  /items:
                    get:
                      parameters:
                        - $ref: 'other.yaml#/components/parameters/Limit'
                      responses:
                        '200': {description: ok}
                """;
        assertThrows(IllegalArgumentException.class, () -> McpApiToolBuilder.parseSpec(yaml));
    }

    @Test
    @DisplayName("local references still resolve — a component parameter keeps its name")
    void localReferencesStillWork() {
        String spec = """
                {"openapi":"3.0.0","info":{"title":"T","version":"1"},
                 "paths":{"/items":{"get":{"operationId":"list",
                   "parameters":[{"$ref":"#/components/parameters/Limit"}],
                   "responses":{"200":{"description":"ok"}}}}},
                 "components":{"parameters":{"Limit":{"name":"limit","in":"query","schema":{"type":"integer"}}}}}
                """;

        var openAPI = assertDoesNotThrow(() -> McpApiToolBuilder.parseSpec(spec));
        assertEquals("limit", openAPI.getPaths().get("/items").getGet().getParameters().get(0).getName());
    }
}
